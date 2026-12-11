package dev.stowling.client.mixin;

import baritone.dq;
import baritone.ff;
import dev.stowling.navigation.ShulkerWalkSurface;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Baritone 1.19.0 MovementHelper: use its position-dependent walk-on check for shulkers.
 * Its normal ascend, collision, and path execution checks still apply. */
@Pseudo
@Mixin(targets = "baritone.cc", remap = false)
public interface BaritoneWalkSurfaceMixin {
    @Inject(method = "c(Lnet/minecraft/world/level/block/state/BlockState;)Lbaritone/dq;",
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void stowling$classifySupport(BlockState state, CallbackInfoReturnable<dq> result) {
        if (state.getBlock() instanceof ShulkerBoxBlock) result.setReturnValue(dq.b); // MAYBE
    }

    @Inject(method = "e(Lbaritone/ff;IIILnet/minecraft/world/level/block/state/BlockState;)Z",
            at = @At("HEAD"), cancellable = true, require = 0)
    private static void stowling$checkSupport(ff access, int x, int y, int z, BlockState state,
            CallbackInfoReturnable<Boolean> result) {
        if (state.getBlock() instanceof ShulkerBoxBlock) result.setReturnValue(ShulkerWalkSurface.supports(x,y,z));
    }
}
