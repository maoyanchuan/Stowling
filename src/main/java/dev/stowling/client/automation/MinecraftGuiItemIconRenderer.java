package dev.stowling.client.automation;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.PoseStack;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.item.ItemModel;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.item.MissingItemModel;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fStack;
import org.joml.Vector4f;

/** Renders vanilla/resource-pack GUI item icons into a private 64x64 transparent target. */
public final class MinecraftGuiItemIconRenderer implements AutoCloseable {
    public static final int ICON_SIZE = 64;
    private static final int RGBA_BYTE_SIZE = ICON_SIZE * ICON_SIZE * 4;
    private static final int FULL_BRIGHT_LIGHT = 15_728_880;
    private static final Vector4f CLEAR_COLOR = new Vector4f(0.0f, 0.0f, 0.0f, 0.0f);

    private final SubmitNodeStorage submitNodeStorage = new SubmitNodeStorage();
    private final PoseStack poseStack = new PoseStack();
    private final Projection projection = new Projection();
    private final ItemStackRenderState renderState = new ItemStackRenderState();
    private TextureTarget target;
    private ProjectionMatrixBuffer projectionMatrixBuffer;
    private boolean closed;

    public boolean isDeviceReady() {
        return !closed && RenderSystem.tryGetDevice() != null;
    }

    /**
     * Submits one offscreen GUI render and schedules an asynchronous GPU readback on the render
     * thread. Returns {@code true} if readback was scheduled (so {@code onPixels} will be called
     * once), or {@code false} if the model cannot be rendered.
     */
    public boolean submit(String model, Consumer<byte[]> onPixels) {
        Objects.requireNonNull(onPixels, "onPixels");
        RenderSystem.assertOnRenderThread();
        if (closed) {
            return false;
        }
        Minecraft minecraft = Minecraft.getInstance();
        GpuDevice device = RenderSystem.tryGetDevice();
        if (minecraft == null || device == null || minecraft.gameRenderer == null
                || minecraft.getModelManager() == null
                || minecraft.getItemModelResolver() == null) {
            return false;
        }
        ItemStack stack = resolveItemStack(minecraft, model);
        if (stack.isEmpty()) {
            return false;
        }
        renderState.clear();
        minecraft.getItemModelResolver().updateForTopItem(
                renderState, stack, ItemDisplayContext.GUI, null, null, 0);
        if (renderState.isEmpty()) {
            return false;
        }

        ensureResources();
        drawCurrentState(minecraft, device);
        return scheduleReadback(device, onPixels);
    }

    private ItemStack resolveItemStack(Minecraft minecraft, String model) {
        Identifier id = model == null ? null : Identifier.tryParse(model);
        if (id == null || id.getPath().isEmpty()) {
            return ItemStack.EMPTY;
        }
        Item item = BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        if (item != null && item != Items.AIR) {
            ItemStack stack = item.getDefaultInstance();
            if (!stack.isEmpty()) {
                return stack;
            }
        }
        ItemModel baked = minecraft.getModelManager().getItemModel(id);
        if (baked == null || baked instanceof MissingItemModel) {
            return ItemStack.EMPTY;
        }
        ItemStack carrier = new ItemStack(Items.PAPER);
        carrier.set(DataComponents.ITEM_MODEL, id);
        return carrier;
    }

    private void ensureResources() {
        if (target == null) {
            target = new TextureTarget(
                    "Stowling item icon", ICON_SIZE, ICON_SIZE, true, GpuFormat.RGBA8_UNORM);
        }
        if (projectionMatrixBuffer == null) {
            projectionMatrixBuffer = new ProjectionMatrixBuffer("Stowling item icon");
        }
    }

    private void drawCurrentState(Minecraft minecraft, GpuDevice device) {
        device.createCommandEncoder().clearColorAndDepthTextures(
                target.getColorTexture(), CLEAR_COLOR, target.getDepthTexture(), 0.0);

        GpuTextureView savedColorOverride = RenderSystem.outputColorTextureOverride;
        GpuTextureView savedDepthOverride = RenderSystem.outputDepthTextureOverride;
        GpuBufferSlice savedProjection = RenderSystem.getProjectionMatrixBuffer();
        ProjectionType savedProjectionType = RenderSystem.getProjectionType();
        GpuBufferSlice savedLights = RenderSystem.getShaderLights();
        ScissorState savedScissor = new ScissorState(
                RenderSystem.getScissorStateForRenderTypeDraws());
        Matrix4fStack modelView = RenderSystem.getModelViewStack();

        modelView.pushMatrix();
        modelView.identity();
        poseStack.pushPose();
        try {
            applyTransform();
            RenderSystem.outputColorTextureOverride = target.getColorTextureView();
            RenderSystem.outputDepthTextureOverride = target.getDepthTextureView();
            projection.setupOrtho(-1000.0f, 1000.0f, ICON_SIZE, ICON_SIZE, true);
            RenderSystem.setProjectionMatrix(
                    projectionMatrixBuffer.getBuffer(projection), ProjectionType.ORTHOGRAPHIC);
            RenderSystem.enableScissorForRenderTypeDraws(0, 0, ICON_SIZE, ICON_SIZE);
            Lighting.Entry lighting = renderState.usesBlockLight()
                    ? Lighting.Entry.ITEMS_3D : Lighting.Entry.ITEMS_FLAT;
            minecraft.gameRenderer.lighting().setupFor(lighting);

            renderState.submit(
                    poseStack, submitNodeStorage, FULL_BRIGHT_LIGHT, OverlayTexture.NO_OVERLAY, 0);
            minecraft.gameRenderer.featureRenderDispatcher().renderAllFeatures(submitNodeStorage);
        } finally {
            poseStack.popPose();
            modelView.popMatrix();
            if (savedScissor.enabled()) {
                RenderSystem.enableScissorForRenderTypeDraws(
                        savedScissor.x(), savedScissor.y(),
                        savedScissor.width(), savedScissor.height());
            } else {
                RenderSystem.disableScissorForRenderTypeDraws();
            }
            RenderSystem.outputColorTextureOverride = savedColorOverride;
            RenderSystem.outputDepthTextureOverride = savedDepthOverride;
            if (savedProjection != null && savedProjectionType != null) {
                RenderSystem.setProjectionMatrix(savedProjection, savedProjectionType);
            }
            if (savedLights != null) {
                RenderSystem.setShaderLights(savedLights);
            }
        }
    }

    private void applyTransform() {
        poseStack.translate(ICON_SIZE / 2.0f, ICON_SIZE / 2.0f, 0.0f);
        if (renderState.isOversizedInGui()) {
            AABB bounds = renderState.getModelBoundingBox();
            double span = Math.max(1.0, Math.max(bounds.getXsize(), bounds.getYsize()));
            float scale = (float) (ICON_SIZE / span);
            Vec3 center = bounds.getCenter();
            poseStack.scale(scale, -scale, scale);
            poseStack.translate((float) -center.x, (float) -center.y, 0.0f);
        } else {
            poseStack.scale(ICON_SIZE, -ICON_SIZE, ICON_SIZE);
        }
    }

    private boolean scheduleReadback(GpuDevice device, Consumer<byte[]> onPixels) {
        GpuBuffer readback = device.createBuffer(
                () -> "Stowling item icon readback",
                GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
                RGBA_BYTE_SIZE);
        try {
            device.createCommandEncoder().copyTextureToBuffer(
                    target.getColorTexture(),
                    readback,
                    0L,
                    () -> handleReadbackComplete(readback, onPixels),
                    0);
            return true;
        } catch (RuntimeException failure) {
            if (!readback.isClosed()) {
                readback.close();
            }
            throw failure;
        }
    }

    private void handleReadbackComplete(GpuBuffer readback, Consumer<byte[]> onPixels) {
        byte[] pixels = null;
        try {
            if (!readback.isClosed()) {
                try (GpuBufferSlice.MappedView mapped = readback.map(true, false)) {
                    ByteBuffer data = mapped.data();
                    if (data.remaining() >= RGBA_BYTE_SIZE) {
                        pixels = new byte[RGBA_BYTE_SIZE];
                        data.get(data.position(), pixels);
                    }
                }
            }
        } finally {
            if (!readback.isClosed()) {
                readback.close();
            }
        }
        onPixels.accept(pixels);
    }

    @Override
    public void close() {
        closed = true;
        if (target != null) {
            target.destroyBuffers();
            target = null;
        }
        if (projectionMatrixBuffer != null) {
            projectionMatrixBuffer.close();
            projectionMatrixBuffer = null;
        }
    }
}
