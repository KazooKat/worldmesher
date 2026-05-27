package net.fabricmc.fabric.impl.client.indigo.renderer.render;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

import java.util.function.Function;

/**
 * Stub of the WorldMesher-specific Indigo render context.
 *
 * <p>The pre-26.1 Fabric Renderer API exposed
 * {@code AbstractTerrainRenderContext} and {@code BlockVertexConsumerProvider}
 * as internal-but-extensible classes that downstream libraries could subclass
 * to integrate with Indigo's terrain pipeline. Fabric API 26.1 ships a new
 * "submit + state" renderer architecture (see {@code AltModelBlockRenderer} in
 * {@code fabric-renderer-api-v1}), and the old extension points no longer
 * exist.</p>
 *
 * <p>Until the Indigo fast path is reworked against the new API, this class is
 * intentionally a stub: constructing or invoking it triggers a fallback in
 * {@code WorldMesh#build()}, which then renders via vanilla
 * {@link net.minecraft.client.renderer.block.ModelBlockRenderer} — that
 * already routes through Fabric's renderer hooks (via
 * {@code AltModelBlockRendererImpl}) when Indigo is loaded.</p>
 *
 * <p>TODO 26.1.2 mojmap: rewrite as an adapter from {@code QuadEmitter} (the new
 * Fabric Renderer API entry point) to a per-layer {@code BufferBuilder} so
 * mods can opt into the Indigo pipeline explicitly if needed.</p>
 */
@SuppressWarnings({"UnstableApiUsage", "unused"})
public class WorldMesherRenderContext {

    private static final String UNSUPPORTED_MESSAGE =
            "WorldMesher Indigo path not yet ported to MC 26.1";

    public WorldMesherRenderContext(BlockAndTintGetter blockView, Function<ChunkSectionLayer, BufferBuilder> bufferFunc) {
        // The constructor itself throws so that the WorldMesh.build() try/catch
        // falls back to the vanilla ModelBlockRenderer path. The signature is
        // kept compatible with the call site to minimise churn there.
        throw new UnsupportedOperationException(UNSUPPORTED_MESSAGE);
    }

    public void tessellateBlock(BlockState blockState, BlockPos blockPos, BlockStateModel model, PoseStack matrixStack) {
        throw new UnsupportedOperationException(UNSUPPORTED_MESSAGE);
    }
}
