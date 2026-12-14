package dev.stowling.client.mixin;

import dev.stowling.client.automation.ItemIconService;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GameRenderer.class)
public abstract class GameRendererItemIconMixin {
    @Inject(
            method = "render",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V",
                    shift = At.Shift.AFTER
            )
    )
    private void stowling$renderPendingItemIcons(
            DeltaTracker deltaTracker, boolean renderLevel, CallbackInfo callback) {
        ItemIconService.SHARED.drainRenderQueue();
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void stowling$closeItemIconRenderer(CallbackInfo callback) {
        ItemIconService.SHARED.closeRenderQueue();
    }
}
