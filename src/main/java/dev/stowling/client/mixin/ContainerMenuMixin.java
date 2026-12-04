package dev.stowling.client.mixin;

import dev.stowling.client.automation.MinecraftContainerInteractions;
import java.util.List;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(AbstractContainerMenu.class)
public abstract class ContainerMenuMixin {
    @Inject(method = "setItem", at = @At("TAIL"))
    private void stowling$slotUpdated(int slot, int state,
            ItemStack stack, CallbackInfo callback) {
        MinecraftContainerInteractions.slotUpdated((AbstractContainerMenu) (Object) this, slot, stack);
    }

    @Inject(method = "initializeContents", at = @At("TAIL"))
    private void stowling$contentsInitialized(int state, List<ItemStack> stacks,
            ItemStack carried, CallbackInfo callback) {
        MinecraftContainerInteractions.contentsInitialized((AbstractContainerMenu) (Object) this, stacks, carried);
    }
}
