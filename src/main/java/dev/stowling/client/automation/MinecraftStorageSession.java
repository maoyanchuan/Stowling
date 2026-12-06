package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import net.minecraft.client.Minecraft;

/** Owns only menus opened by one independent classification storage subflow. */
final class MinecraftStorageSession {
    private final Access access;
    private ContainerTarget retainedTarget;
    private Object retainedMenu;
    private String retainedBlockType;

    MinecraftStorageSession(Minecraft minecraft) {
        this(new ClientAccess(minecraft, minecraft.player, minecraft.level));
    }

    MinecraftStorageSession(Access access) {
        this.access = access;
    }

    String begin(ContainerTarget target) {
        if (!target.equals(retainedTarget) || !access.valid(target, retainedMenu)) {
            closeMenu();
            return null;
        }
        String blockType = retainedBlockType;
        retainedTarget = null;
        retainedMenu = null;
        retainedBlockType = null;
        return blockType;
    }

    boolean retain(ContainerTarget target, String blockType) {
        Object menu = access.menu();
        if (access.valid(target, menu)) {
            retainedTarget = target;
            retainedMenu = menu;
            retainedBlockType = blockType;
            return true;
        }
        return false;
    }

    void close() {
        closeMenu();
    }

    private void closeMenu() {
        if (retainedMenu != null) access.close(retainedMenu);
        retainedTarget = null;
        retainedMenu = null;
        retainedBlockType = null;
    }

    interface Access {
        Object menu();

        boolean valid(ContainerTarget target, Object menu);

        void close(Object menu);
    }

    private record ClientAccess(Minecraft minecraft, Object player, Object level) implements Access {
        @Override
        public Object menu() {
            return MinecraftVisitMenu.displayed(minecraft);
        }

        @Override
        public boolean valid(ContainerTarget target, Object menu) {
            return menu != null && menu == menu() && minecraft.player == player
                    && minecraft.level == level && minecraft.player != null
                    && MinecraftContainerInteractions.ready(minecraft.player.containerMenu)
                    && minecraft.player.containerMenu.getCarried().isEmpty()
                    && target.entrances().stream().anyMatch(entrance ->
                            minecraft.player.isWithinBlockInteractionRange(
                                    new net.minecraft.core.BlockPos(entrance.x(), entrance.y(),
                                            entrance.z()), 0.0D))
                    && ContainerStandingAccess.canOpen(minecraft.player, target);
        }

        @Override
        public void close(Object menu) {
            if (menu == menu() && minecraft.player == player && minecraft.level == level
                    && minecraft.player != null
                    && minecraft.player.containerMenu.getCarried().isEmpty()) {
                dev.stowling.v2.runtime.TaskTrace.event("CALL", "game.closeContainer",
                        "reason=classification-session-release", 0, false);
                minecraft.player.closeContainer();
            }
        }
    }
}
