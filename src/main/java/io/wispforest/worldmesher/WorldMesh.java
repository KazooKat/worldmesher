package io.wispforest.worldmesher;

import com.google.common.collect.HashMultimap;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexSorting;
import io.wispforest.worldmesher.render.FluidVertexConsumer;
import io.wispforest.worldmesher.render.MeshRenderView;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.DynamicUniforms;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayerGroup;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.apache.commons.lang3.function.TriFunction;
import org.jetbrains.annotations.Nullable;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;

public class WorldMesh {

    private static final Logger LOGGER = LoggerFactory.getLogger(WorldMesh.class);

    // Render setup data
    private final BlockAndTintGetter world;
    private final BlockPos from, to;
    private final AABB dimensions;

    private final boolean cull;

	// TODO: figure out a viable replacement for this
    private final Runnable renderStartAction;
    private final Runnable renderEndAction;

    private final TriFunction<Player, BlockPos, BlockPos, List<Entity>> entitySupplier;
    private DynamicRenderInfo renderInfo = DynamicRenderInfo.EMPTY;
    private boolean entitiesFrozen;
    private boolean freezeEntities;

    // Build process data
    private MeshState state = MeshState.NEW;

    private float buildProgress = 0;
    private @Nullable CompletableFuture<Void> buildFuture = null;

    // Vertex storage
    private final Map<ChunkSectionLayer, Buffers> bufferStorage = new HashMap<>();

    // Lazily-created sampler used when rendering the mesh sections
    private static @Nullable GpuSampler chunkLayerSampler = null;

    private WorldMesh(BlockAndTintGetter world, BlockPos from, BlockPos to, boolean cull, boolean useGlobalNeighbors, boolean freezeEntities, Runnable renderStartAction, Runnable renderEndAction, TriFunction<Player, BlockPos, BlockPos, List<Entity>> entitySupplier) {
        this.from = from;
        this.to = to;

        this.world = useGlobalNeighbors
                ? world
                : new MeshRenderView(world, from, to);

        this.cull = cull;
        this.freezeEntities = freezeEntities;
        this.dimensions = AABB.encapsulatingFullBlocks(this.from, this.to);
        this.entitySupplier = entitySupplier;

        this.renderStartAction = renderStartAction;
        this.renderEndAction = renderEndAction;

        this.scheduleRebuild();
    }

    /**
     * Renders this world mesh into the current framebuffer, translated using the given matrix
     *
     * @param matrices The translation matrices. This is applied to the entire mesh
     */
    public void render(PoseStack matrices) {
        if (!this.canRender()) {
            throw new IllegalStateException("World mesh not prepared!");
        }

		var state = renderBlockLayers(bufferStorage, matrices.last().pose());

	    Minecraft.getInstance().gameRenderer.lighting().setupFor(com.mojang.blaze3d.platform.Lighting.Entry.LEVEL);
		state.renderGroup(ChunkSectionLayerGroup.OPAQUE, getChunkLayerSampler());
	    state.renderGroup(ChunkSectionLayerGroup.TRANSLUCENT, getChunkLayerSampler());
    }

	private static GpuSampler getChunkLayerSampler() {
		if (chunkLayerSampler == null) {
			chunkLayerSampler = RenderSystem.getDevice().createSampler(
					AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
					FilterMode.LINEAR, FilterMode.LINEAR,
					1, OptionalDouble.empty());
		}
		return chunkLayerSampler;
	}

	private ChunkSectionsToRender renderBlockLayers(Map<ChunkSectionLayer, Buffers> bufferStorage, Matrix4fc posMatrix) {
		EnumMap<ChunkSectionLayer, Int2ObjectOpenHashMap<List<RenderPass.Draw<GpuBufferSlice[]>>>> drawGroupsPerLayer = new EnumMap<>(ChunkSectionLayer.class);
		int maxIndicesRequired = 0;

		for (ChunkSectionLayer layer : ChunkSectionLayer.values()) {
			drawGroupsPerLayer.put(layer, new Int2ObjectOpenHashMap<>());
		}

		GpuTextureView blockAtlas = Minecraft.getInstance().getTextureManager()
				.getTexture(TextureAtlas.LOCATION_BLOCKS).getTextureView();
		int atlasWidth = blockAtlas.texture().getWidth(0);
		int atlasHeight = blockAtlas.texture().getHeight(0);

		List<DynamicUniforms.ChunkSectionInfo> sectionInfos = new ArrayList<>();
		// Single section worth of info — origin (0,0,0), full visibility on all sides
		int sectionInfoIndex = 0;
		sectionInfos.add(new DynamicUniforms.ChunkSectionInfo(
				new Matrix4f(posMatrix),
				0, 0, 0,
				-1,
				atlasWidth, atlasHeight
		));

		for (ChunkSectionLayer layer : ChunkSectionLayer.values()) {
			var buffers = bufferStorage.get(layer);
			if (buffers == null) continue;

			GpuBuffer vertexBuffer = buffers.vertexBuffer();
			GpuBuffer indexBuffer = null;
			com.mojang.blaze3d.IndexType indexType = null;
			if (buffers.indexBuffer() == null) {
				if (buffers.indexCount() > maxIndicesRequired) maxIndicesRequired = buffers.indexCount();
			} else {
				indexBuffer = buffers.indexBuffer();
				indexType = buffers.indexType();
			}

			int finalSectionInfoIndex = sectionInfoIndex;
			List<RenderPass.Draw<GpuBufferSlice[]>> draws = new ArrayList<>();
			draws.add(new RenderPass.Draw<>(
					0,
					vertexBuffer,
					indexBuffer,
					indexType,
					0,
					buffers.indexCount(),
					0,
					(sectionUbos, uploader) -> uploader.upload("ChunkSection", sectionUbos[finalSectionInfoIndex])
			));
			drawGroupsPerLayer.get(layer).put(0, draws);
		}

		GpuBufferSlice[] chunkSectionInfos = RenderSystem.getDynamicUniforms()
				.writeChunkSections(sectionInfos.toArray(new DynamicUniforms.ChunkSectionInfo[0]));
		return new ChunkSectionsToRender(blockAtlas, drawGroupsPerLayer, maxIndicesRequired, chunkSectionInfos);
	}

    /**
     * Checks whether this mesh is ready for rendering
     */
    public boolean canRender() {
        return this.state.canRender;
    }

    /**
     * Returns the current state of this mesh, used to indicate building progress and rendering availability
     *
     * @return The current {@code MeshState} constant
     */
    public MeshState state() {
        return this.state;
    }

    /**
     * Renamed to {@link #state()}
     */
    @Deprecated(forRemoval = true)
    public MeshState getState() {
        return this.state();
    }

    /**
     * How much of this mesh is built
     *
     * @return The build progress of this mesh
     */
    public float buildProgress() {
        return this.buildProgress;
    }

    /**
     * Renamed to {@link #buildProgress()}
     */
    @Deprecated(forRemoval = true)
    public float getBuildProgress() {
        return this.buildProgress();
    }

    /**
     * @return An object describing the entities and block
     * entities in the area this mesh is covering, with positions
     * relative to the mesh
     */
    public DynamicRenderInfo renderInfo() {
        return this.renderInfo;
    }

    /**
     * Renamed to {@link #renderInfo()}
     */
    @Deprecated(forRemoval = true)
    public DynamicRenderInfo getRenderInfo() {
        return this.renderInfo();
    }

    /**
     * @return The origin position of this mesh's area
     */
    public BlockPos startPos() {
        return this.from;
    }

    /**
     * @return The end position of this mesh's area
     */
    public BlockPos endPos() {
        return this.to;
    }

    public boolean entitiesFrozen() {
        return this.entitiesFrozen;
    }

    public void setFreezeEntities(boolean freezeEntities) {
        this.freezeEntities = freezeEntities;
    }

    /**
     * @return The dimensions of this mesh's entire area
     */
    public AABB dimensions() {
        return dimensions;
    }

    /**
     * Reset this mesh to {@link MeshState#NEW}, releasing
     * all vertex buffers in the process
     */
    public void reset() {
        this.bufferStorage.forEach((renderLayer, buffers) -> buffers.close());
        this.bufferStorage.clear();

        this.state = MeshState.NEW;
    }

    /**
     * Renamed to {@link #reset()}
     */
    @Deprecated(forRemoval = true)
    public void clear() {
        this.reset();
    }

    /**
     * Schedule a rebuild of this mesh on
     * the main worker executor
     */
    public synchronized void scheduleRebuild() {
        this.scheduleRebuild(Minecraft.getInstance());
    }

    /**
     * Schedule a rebuild of this mesh,
     * on the supplied executor
     *
     * @return A future completing when the build process is finished,
     * or {@code null} if this mesh is already building
     */
    public synchronized CompletableFuture<Void> scheduleRebuild(Executor executor) {
        if (this.buildFuture != null) return this.buildFuture;

        this.buildProgress = 0;
        this.state = this.state != MeshState.NEW
                ? MeshState.REBUILDING
                : MeshState.BUILDING;

        this.buildFuture = CompletableFuture.runAsync(this::build, executor).whenComplete((unused, throwable) -> {
            this.buildFuture = null;

            if (throwable == null) {
                state = MeshState.READY;
            } else {
                LOGGER.warn("World mesh building failed", throwable);
                state = MeshState.CORRUPT;
            }
        });

        return this.buildFuture;
    }

    private void build() {
		RenderSystem.assertOnRenderThread(); // Everything in here must be run in the render thread, so enforce that.
        var bufferBuilderPack = new SectionBufferBuilderPack();

        var client = Minecraft.getInstance();
        var blockColors = client.getBlockColors();
        var modelManager = client.getModelManager();
        var blockModelSet = modelManager.getBlockStateModelSet();
        FluidStateModelSet fluidStateModelSet = modelManager.getFluidStateModelSet();

        // Vanilla equivalents of the old BlockRenderManager helpers
        var blockRenderer = new ModelBlockRenderer(true, this.cull, blockColors);
        var fluidRenderer = new FluidRenderer(fluidStateModelSet);

        var matrices = new PoseStack();
        var builderStorage = new HashMap<ChunkSectionLayer, BufferBuilder>();

        // TODO 26.1.2 mojmap: Fabric API 0.144.0+26.1 dropped the legacy
        // fabric-renderer-api-v1 / fabric-renderer-indigo modules; the previous
        // Indigo fast path (WorldMesherRenderContext extends AbstractTerrainRenderContext)
        // therefore no longer compiles. Vanilla's ModelBlockRenderer already routes
        // through whichever renderer is active when Indigo is reinstated, so the
        // mesh continues to render correctly through the vanilla path below.

        this.entitiesFrozen = this.freezeEntities;
        var entitiesList = this.entitySupplier.apply(client.player, this.from, this.to.offset(1, 1, 1))
                .stream()
                .map(entity -> {
                    if (this.freezeEntities) {
                        var originalEntity = entity;
                        entity = entity.getType().create(client.level, EntitySpawnReason.LOAD);

                        // Entity#copyFrom / copyPositionAndRotation no longer exist in 26.1 mojmap.
                        // copyPosition snapshots position+rotation+motion from the source entity,
                        // which covers the visual freezing the original code performed.
                        entity.copyPosition(originalEntity);
                        entity.tick();
                    }

                    return new DynamicRenderInfo.EntityEntry(
                            entity,
                            client.getEntityRenderDispatcher().getPackedLightCoords(entity, 0)
                    );
                }).toList();

        var blockEntities = new HashMap<BlockPos, BlockEntity>();

        int currentBlockIndex = 0;
        int blocksToBuild = (this.to.getX() - this.from.getX() + 1)
                * (this.to.getY() - this.from.getY() + 1)
                * (this.to.getZ() - this.from.getZ() + 1);

        for (var pos : BlockPos.betweenClosed(this.from, this.to)) {
            currentBlockIndex++;
            this.buildProgress = currentBlockIndex / (float) blocksToBuild;

            var state = world.getBlockState(pos);
            if (state.isAir()) continue;

            var renderPos = pos.subtract(from);
            if (world.getBlockEntity(pos) != null) {
                blockEntities.put(renderPos, world.getBlockEntity(pos));
            }

            if (!world.getFluidState(pos).isEmpty()) {
                var fluidState = world.getFluidState(pos);
                var fluidLayer = fluidStateModelSet.get(fluidState).layer();

                matrices.pushPose();
                matrices.translate(-(pos.getX() & 15), -(pos.getY() & 15), -(pos.getZ() & 15));
                matrices.translate(renderPos.getX(), renderPos.getY(), renderPos.getZ());

                // Build a transient FluidRenderer.Output that targets our builder pack for the resolved layer
                final FluidVertexConsumer fluidConsumer = new FluidVertexConsumer(
                        this.getOrCreateBuilder(bufferBuilderPack, builderStorage, fluidLayer),
                        matrices.last().pose()
                );
                FluidRenderer.Output fluidOutput = layer -> fluidConsumer;
                fluidRenderer.tesselate(this.world, pos, fluidOutput, state, fluidState);

                matrices.popPose();
            }

            matrices.pushPose();
            matrices.translate(renderPos.getX(), renderPos.getY(), renderPos.getZ());

            final var model = blockModelSet.get(state);
			// Vanilla path: build a BlockQuadOutput that routes each quad to the layer-specific BufferBuilder.
			// The BakedQuad's MaterialInfo carries the target ChunkSectionLayer.
			BlockQuadOutput quadOutput = (qx, qy, qz, quad, instance) -> {
				ChunkSectionLayer targetLayer = quad.materialInfo().layer();
				BufferBuilder builder = this.getOrCreateBuilder(bufferBuilderPack, builderStorage, targetLayer);
				builder.putBlockBakedQuad(qx, qy, qz, quad, instance);
			};

			blockRenderer.tesselateBlock(
					quadOutput,
					0.0F, 0.0F, 0.0F,
					this.world,
					pos,
					state,
					model,
					state.getSeed(pos)
			);

            matrices.popPose();
        }

        this.bufferStorage.forEach((renderLayer, buffers) -> buffers.close());
        this.bufferStorage.clear();

        builderStorage.forEach((renderLayer, bufferBuilder) -> {
            MeshData built = bufferBuilder.build();
            if (built == null) return;

            if (renderLayer.translucent()) {
                var camera = client.gameRenderer.mainCamera();
                built.sortQuads(bufferBuilderPack.buffer(renderLayer),
                        VertexSorting.byDistance(
                                (float) camera.position().x - (float) from.getX(),
                                (float) camera.position().y - (float) from.getY(),
                                (float) camera.position().z - (float) from.getZ()));
            }

	        GpuBuffer vertexBuffer = RenderSystem.getDevice()
		            .createBuffer(
				            () -> "WorldMesher vertex buffer",
				            GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST,
				            built.vertexBuffer()
		            );

	        ByteBuffer indices = built.indexBuffer();
	        GpuBuffer indexBuffer = indices != null
		            ? RenderSystem.getDevice()
		            .createBuffer(
				            () -> "WorldMesher index buffer",
				            GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_COPY_DST,
				            indices
		            )
		            : null;

            var discardedBuffer = this.bufferStorage.put(renderLayer, new Buffers(vertexBuffer, indexBuffer, built.drawState().indexCount(), built.drawState().indexType()));
            if (discardedBuffer != null) {
                discardedBuffer.close();
            }

            built.close();
        });

        var entities = HashMultimap.<Vec3, DynamicRenderInfo.EntityEntry>create();
        for (var entityEntry : entitiesList) {
            entities.put(
                    entityEntry.entity().position().subtract(this.from.getX(), this.from.getY(), this.from.getZ()),
                    entityEntry
            );
        }

        bufferBuilderPack.close();
        this.renderInfo = new DynamicRenderInfo(
                blockEntities, entities
        );
    }

    private BufferBuilder getOrCreateBuilder(SectionBufferBuilderPack bufferBuilderPack, Map<ChunkSectionLayer, BufferBuilder> builderStorage, ChunkSectionLayer layer) {
        return builderStorage.computeIfAbsent(layer, renderLayer -> {
            ByteBufferBuilder allocator = bufferBuilderPack.buffer(layer);
            return new BufferBuilder(allocator, com.mojang.blaze3d.PrimitiveTopology.QUADS, layer.vertexFormat());
        });
    }

    /**
     * Holds the GPU buffers produced for a single render layer. Replaces the
     * yarn-mapped {@code net.minecraft.client.render.chunk.Buffers} record,
     * which has no direct equivalent in MC 26.1 mojmap (vanilla now uses
     * internal {@code SectionRenderDispatcher$SectionUberBuffers}).
     */
    private record Buffers(GpuBuffer vertexBuffer, @Nullable GpuBuffer indexBuffer, int indexCount, com.mojang.blaze3d.IndexType indexType) {
        public void close() {
            this.vertexBuffer.close();
            if (this.indexBuffer != null) {
                this.indexBuffer.close();
            }
        }
    }

    public static class Builder {

        private final BlockAndTintGetter world;
        private final TriFunction<Player, BlockPos, BlockPos, List<Entity>> entitySupplier;

        private final BlockPos origin;
        private final BlockPos end;
        private boolean cull = true;
        private boolean useGlobalNeighbors = false;
        private boolean freezeEntities = false;

        private Runnable startAction = () -> {
        };
        private Runnable endAction = () -> {
        };

        @Deprecated(forRemoval = true)
        public Builder(BlockAndTintGetter world, BlockPos origin, BlockPos end, Function<Player, List<Entity>> entitySupplier) {
            this.world = world;
            this.origin = origin;
            this.end = end;
            this.entitySupplier = (player, $, $$) -> entitySupplier.apply(player);
        }

        public Builder(BlockAndTintGetter world, BlockPos origin, BlockPos end, TriFunction<Player, BlockPos, BlockPos, List<Entity>> entitySupplier) {
            this.world = world;
            this.origin = origin;
            this.end = end;
            this.entitySupplier = entitySupplier;
        }

        public Builder(ClientLevel world, BlockPos origin, BlockPos end) {
            this((BlockAndTintGetter) world, origin, end, (except, min, max) -> world.getEntities(except, AABB.encapsulatingFullBlocks(min, max), entity -> !(entity instanceof Player)));
        }

        public Builder(BlockAndTintGetter world, BlockPos origin, BlockPos end) {
            this(world, origin, end, (except, min, max) -> List.of());
        }

        public Builder disableCulling() {
            this.cull = false;
            return this;
        }

        public Builder useGlobalNeighbors() {
            this.useGlobalNeighbors = true;
            return this;
        }

        public Builder freezeEntities() {
            this.freezeEntities = true;
            return this;
        }

        public Builder renderActions(Runnable startAction, Runnable endAction) {
            this.startAction = startAction;
            this.endAction = endAction;
            return this;
        }

        public WorldMesh build() {
            BlockPos start = new BlockPos(Math.min(origin.getX(), end.getX()), Math.min(origin.getY(), end.getY()), Math.min(origin.getZ(), end.getZ()));
            BlockPos target = new BlockPos(Math.max(origin.getX(), end.getX()), Math.max(origin.getY(), end.getY()), Math.max(origin.getZ(), end.getZ()));

            return new WorldMesh(world, start, target, cull, useGlobalNeighbors, freezeEntities, startAction, endAction, entitySupplier);
        }
    }

    public enum MeshState {
        NEW(false, false),
        BUILDING(true, false),
        REBUILDING(true, true),
        READY(false, true),
        CORRUPT(false, false);

        public final boolean isBuildStage;
        public final boolean canRender;

        MeshState(boolean buildStage, boolean canRender) {
            this.isBuildStage = buildStage;
            this.canRender = canRender;
        }
    }

}
