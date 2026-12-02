package com.wwwwz.aigcs.client.gpu;

import java.io.IOException;

import org.joml.Matrix4f;
import org.slf4j.Logger;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.BufferUploader;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;

/**
 * GPU path of the map canvas.
 * <p>
 * The map texture stores the relief shade byte in its alpha channel when
 * hardware acceleration is enabled. The custom shader reconstructs the shade
 * factor per screen pixel, so the CPU rasteriser only copies the sampled tile
 * colours and the GPU performs the shading, filtering and scaling of the whole
 * canvas. Without hardware acceleration the renderer uses the normal GUI blit
 * and CPU shading.
 */
public final class GlMapShader {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final ResourceLocation SHADER_ID = ResourceLocation.fromNamespaceAndPath("m4cne", "gpu_map");

    private static volatile ShaderInstance instance;
    private static boolean loggedActive;

    private GlMapShader() {
    }

    /** Registers the shader with NeoForge's shader loading pass. */
    public static void onRegisterShaders(RegisterShadersEvent event) {
        try {
            ShaderInstance shader = new ShaderInstance(event.getResourceProvider(), SHADER_ID.toString(),
                    DefaultVertexFormat.POSITION_TEX);
            event.registerShader(shader, loaded -> instance = loaded);
        } catch (IOException | RuntimeException exception) {
            LOGGER.error("Could not load the hardware accelerated map shader", exception);
        }
    }

    public static boolean available() {
        return instance != null;
    }

    /**
     * Draws the map texture with per-pixel GPU shading.
     *
     * @param shadingStrength {@code map.shadingStrength}, 0 disables the shade
     * @return {@code false} when the shader is not available
     */
    public static boolean draw(GuiGraphics graphics, ResourceLocation texture, int x, int y, int width,
            int height, double shadingStrength) {
        ShaderInstance shader = instance;
        if (shader == null) {
            return false;
        }
        if (!loggedActive) {
            loggedActive = true;
            LOGGER.info("Hardware accelerated map shader is drawing the map");
        }
        shader.safeGetUniform("ShadingStrength").set((float) shadingStrength);
        RenderSystem.setShader(() -> shader);
        RenderSystem.setShaderTexture(0, texture);
        Matrix4f matrix = graphics.pose().last().pose();
        BufferBuilder buffer = Tesselator.getInstance().begin(VertexFormat.Mode.QUADS,
                DefaultVertexFormat.POSITION_TEX);
        buffer.addVertex(matrix, x, y + height, 0.0F).setUv(0.0F, 1.0F);
        buffer.addVertex(matrix, x + width, y + height, 0.0F).setUv(1.0F, 1.0F);
        buffer.addVertex(matrix, x + width, y, 0.0F).setUv(1.0F, 0.0F);
        buffer.addVertex(matrix, x, y, 0.0F).setUv(0.0F, 0.0F);
        BufferUploader.drawWithShader(buffer.buildOrThrow());
        return true;
    }
}
