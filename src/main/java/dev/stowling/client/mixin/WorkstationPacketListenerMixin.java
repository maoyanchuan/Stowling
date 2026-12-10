package dev.stowling.client.mixin;

import dev.stowling.client.automation.MinecraftWorkstationInteraction;
import dev.stowling.client.automation.WorkstationSyncObserver;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetPlayerInventoryPacket;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.StonecutterMenu;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientPacketListener.class)
public abstract class WorkstationPacketListenerMixin {
    @Inject(method = "handleOpenScreen", at = @At("TAIL"))
    private void stowling$workstationOpened(ClientboundOpenScreenPacket packet, CallbackInfo ci) {
        MinecraftWorkstationInteraction.menuOpened(Minecraft.getInstance().player.containerMenu);
    }

    @Inject(method = "handleContainerContent", at = @At("TAIL"))
    private void stowling$workstationContents(ClientboundContainerSetContentPacket packet, CallbackInfo ci) {
        var menu = Minecraft.getInstance().player.containerMenu;
        if (menu.containerId == packet.containerId()) {
            WorkstationSyncObserver.contents(menu, packet.items(), packet.carriedItem());
        }
    }

    @Inject(method = "handleContainerSetSlot", at = @At("TAIL"))
    private void stowling$workstationSlot(ClientboundContainerSetSlotPacket packet, CallbackInfo ci) {
        var menu = Minecraft.getInstance().player.containerMenu;
        if (menu.containerId == packet.getContainerId()) {
            WorkstationSyncObserver.slot(menu, packet.getSlot(), packet.getItem());
        }
    }

    @Inject(method = "handleSetCursorItem", at = @At("TAIL"))
    private void stowling$workstationCursor(ClientboundSetCursorItemPacket packet, CallbackInfo ci) {
        WorkstationSyncObserver.cursor(Minecraft.getInstance().player.containerMenu, packet.contents());
    }

    @Inject(method = "handleSetPlayerInventory", at = @At("TAIL"))
    private void stowling$workstationInventory(ClientboundSetPlayerInventoryPacket packet, CallbackInfo ci) {
        var player = Minecraft.getInstance().player;
        var menu = player.containerMenu;
        if (menu instanceof CraftingMenu || menu instanceof StonecutterMenu) {
            for (var slot : menu.slots) {
                if (slot.container == player.getInventory() && slot.getContainerSlot() == packet.slot()) {
                    WorkstationSyncObserver.slot(menu, slot.index, packet.contents());
                }
            }
        }
    }
}
