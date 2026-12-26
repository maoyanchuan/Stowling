package dev.stowling.client.mixin;

import dev.stowling.client.automation.MinecraftFoodUseAccess;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public abstract class MinecraftFoodUseMixin implements MinecraftFoodUseAccess {
    @Unique
    private final dev.stowling.automation.FoodUseGuard stowling$guard =
            new dev.stowling.automation.FoodUseGuard();

    @Override
    public dev.stowling.automation.FoodUseGuard stowling$foodUseGuard() {
        return stowling$guard;
    }

    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
    private void stowling$guardFoodUse(CallbackInfo callback) {
        if (stowling$foodUseGuard().blocksWorldUse()) {
            callback.cancel();
        }
    }
}
