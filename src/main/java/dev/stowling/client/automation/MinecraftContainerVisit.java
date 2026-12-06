package dev.stowling.client.automation;

import dev.stowling.automation.MovementRequest;
import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.EnderChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

final class MinecraftContainerVisit {
    private static final int OPEN_TIMEOUT_TICKS = 240;
    private static final int VISIT_TIMEOUT_TICKS = 2400;

    private final Minecraft minecraft;
    private final ContainerTarget target;
    private final NavigationPort navigation;
    private final List<BlockPosition> entrances;
    private final boolean avoidPickups;
    private MinecraftVisitMenu menus;
    private ContainerApproach approach;
    private BlockPosition openRequested;
    private int openTicks;
    private int visitTicks;
    private final boolean reusePosition;
    private final boolean tightApproach;
    private String expectedBlockType;

    MinecraftContainerVisit(Minecraft minecraft, NavigationPort navigation, ContainerTarget target,
            boolean reusePosition, boolean tightApproach) {
        this(minecraft, navigation, target, true, reusePosition, tightApproach);
    }

    MinecraftContainerVisit(Minecraft minecraft, NavigationPort navigation,
            ContainerTarget target, boolean avoidPickups,
            boolean reusePosition, boolean tightApproach) {
        this.minecraft = minecraft;
        this.navigation = dev.stowling.v2.runtime.TaskTracePorts.wrap(NavigationPort.class,
                navigation);
        this.target = target;
        this.avoidPickups = avoidPickups;
        this.reusePosition = reusePosition;
        this.tightApproach = tightApproach;
        expectedBlockType = target.type();
        entrances = new ArrayList<>(target.entrances());
        approach = MovementRequest.toInteraction(this.navigation, entrances, target.standingArea(),
                avoidPickups, reusePosition, target.classificationStanding(), tightApproach);
    }

    AbstractContainerMenu menu() {
        return menus == null ? null : menus.current();
    }

    MinecraftContainerInteractions.Batch beginBatch() {
        var current = menu();
        if (current == null) throw new IllegalStateException("容器交互会话已失效");
        return new MinecraftContainerInteractions.Batch(minecraft, current);
    }

    String expectedBlockType() {
        return expectedBlockType;
    }

    void adoptDisplayedMenu(MinecraftVisitMenu displayed, String blockType) {
        expectedBlockType = blockType;
        menus = displayed;
        menus.observeOpening();
    }

    void closeMenu() {
        if (menus == null) return;
        var menu = requestedOpen() ? menus.observeOpening() : menus.current();
        menus.end();
        if (menu != null) minecraft.player.closeContainer();
    }

    TaskModuleResult tick() {
        if (requestedOpen()) {
            if (menus.ready()) {
                return TaskModuleResult.succeeded("已打开容器 " + target.position());
            }
            if (menus.ended()) return TaskModuleResult.failed("容器菜单已关闭或被替换");
        }
        if (minecraft.player == null || minecraft.gameMode == null || minecraft.level == null
                || ++visitTicks > VISIT_TIMEOUT_TICKS) {
            cancelNavigation();
            return TaskModuleResult.failed("容器访问中断或超时 " + target.position());
        }
        if (openRequested != null) {
            if (menu() != null) return TaskModuleResult.waiting("等待容器槽位同步");
            if (++openTicks <= OPEN_TIMEOUT_TICKS) {
                return TaskModuleResult.waiting("等待容器打开 " + openRequested);
            }
            entrances.remove(openRequested);
            if (entrances.isEmpty()) {
                cancelNavigation();
                return TaskModuleResult.failed("已到操作位置，但容器未打开 " + target.position());
            }
            openTicks = 0;
            approach = MovementRequest.toInteraction(navigation, entrances, target.standingArea(),
                    avoidPickups, reusePosition, target.classificationStanding(), tightApproach);
            openRequested = null;
        }
        if (minecraft.gui.screen() != null) {
            if (!minecraft.player.containerMenu.getCarried().isEmpty()) {
                return TaskModuleResult.waiting("等待鼠标上的物品归位");
            }
            dev.stowling.v2.runtime.TaskTrace.event("CALL", "game.closeContainer",
                    "reason=open-next-container", 0, false);
            minecraft.player.closeContainer();
            return TaskModuleResult.waiting("正在关闭上一容器");
        }
        // Keep checking the same entrance while the player holds sneak.
        NavigationStatus status = approach.reached() != null && minecraft.player.isSecondaryUseActive()
                ? NavigationStatus.ARRIVED : approach.tick();
        if (status == NavigationStatus.FAILED) {
            return TaskModuleResult.unreachable(target.position());
        }
        if (status == NavigationStatus.NAVIGATING) {
            return TaskModuleResult.waiting("正在前往容器 " + target.position());
        }
        BlockPosition reached = approach.reached();
        BlockPos position = new BlockPos(reached.x(), reached.y(), reached.z());
        if (!minecraft.player.isWithinBlockInteractionRange(position, 0.0D)) {
            cancelNavigation();
            return TaskModuleResult.failed("最终站位够不到容器 " + reached);
        }
        return openAt(reached, minecraft.level.getBlockState(position), minecraft.level.getBlockEntity(position),
                minecraft.player.isSecondaryUseActive(), hand -> useItemOn(position, hand));
    }

    TaskModuleResult openAt(BlockPosition reached, BlockState state, BlockEntity entity, boolean sneaking,
            Consumer<InteractionHand> interact) {
        String actualType = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        // Coordinate-only requests have no scanned ID. Bind the first real inventory to this access.
        if (expectedBlockType.equals("container")
                && (entity instanceof Container && entity instanceof MenuProvider || entity instanceof EnderChestBlockEntity)) {
            expectedBlockType = actualType;
        }
        if (!expectedBlockType.equals(actualType)) {
            cancelNavigation();
            return TaskModuleResult.failed("目标方块不匹配 " + reached + "，预期 " + expectedBlockType + "，实际 " + actualType);
        }
        if (sneaking) return TaskModuleResult.waiting("等待解除潜行后打开容器");
        openRequested = reached;
        interact.accept(InteractionHand.MAIN_HAND);
        return TaskModuleResult.waiting("等待容器打开 " + openRequested);
    }

    MinecraftContainerVisit reopen() {
        var next = new MinecraftContainerVisit(minecraft, navigation, target, avoidPickups, reusePosition, tightApproach);
        next.expectedBlockType = expectedBlockType;
        return next;
    }

    private void useItemOn(BlockPos position, InteractionHand hand) {
        menus = MinecraftVisitMenu.forClient(minecraft);
        dev.stowling.v2.runtime.TaskTrace.event("CALL", "game.useItemOn",
                "openContainer=" + openRequested, 0, false);
        var interaction = minecraft.gameMode.useItemOn(minecraft.player, hand,
                new BlockHitResult(Vec3.atCenterOf(position), Direction.UP, position, false));
        dev.stowling.v2.runtime.TaskTrace.event("RETURN", "game.useItemOn",
                dev.stowling.v2.runtime.TaskTraceValues.describe(interaction), 0, false);
    }

    boolean targets(ContainerTarget candidate) {
        return target.equals(candidate);
    }

    boolean requestedOpen() {
        return openRequested != null;
    }

    void cancelNavigation() {
        if (approach != null) approach.cancel();
    }

    void handOffMenu() {
        menus.end();
        cancelNavigation();
    }
}
