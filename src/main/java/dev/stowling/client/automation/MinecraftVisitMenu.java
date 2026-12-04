package dev.stowling.client.automation;

import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.AbstractContainerMenu;

/** Binds the first displayed menu after an open request, including while its slots load. */
final class MinecraftVisitMenu {
    private final Supplier<AbstractContainerMenu> displayed;
    private AbstractContainerMenu owned;
    private boolean ended;

    MinecraftVisitMenu(Supplier<AbstractContainerMenu> displayed) {
        this.displayed = displayed;
    }

    static MinecraftVisitMenu forClient(Minecraft minecraft) {
        var player = minecraft.player;
        var level = minecraft.level;
        return new MinecraftVisitMenu(() -> minecraft.player == player && minecraft.level == level
                ? displayed(minecraft) : null);
    }

    static AbstractContainerMenu displayed(Minecraft minecraft) {
        return minecraft.player != null
                && minecraft.gui.screen() instanceof AbstractContainerScreen<?> screen
                && screen.getMenu() == minecraft.player.containerMenu
                && screen.getMenu() != minecraft.player.inventoryMenu ? screen.getMenu() : null;
    }

    AbstractContainerMenu observeOpening() {
        if (!ended && owned == null) owned = displayed.get();
        return current();
    }

    AbstractContainerMenu current() {
        if (owned != null && displayed.get() != owned) end();
        return owned;
    }

    boolean ready() {
        var menu = observeOpening();
        return menu != null && MinecraftContainerInteractions.ready(menu);
    }

    boolean ended() {
        return ended;
    }

    void end() {
        owned = null;
        ended = true;
    }
}
