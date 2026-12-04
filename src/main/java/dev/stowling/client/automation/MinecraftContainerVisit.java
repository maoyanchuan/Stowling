package dev.stowling.client.automation;

import dev.stowling.automation.ContainerApproach;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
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
    private boolean directAttempted;
    private Instant directDeadline;
    private BlockPosition openRequested;
    private int openTicks;
    private int visitTicks;
    private final MinecraftContainerOpenHand hand;
    private final boolean restoreHandOnOpen;
    private final boolean reusePosition;
    private final boolean tightApproach;
    private final boolean allowFullInventoryOpenFallback;

    MinecraftContainerVisit(Minecraft minecraft, NavigationPort navigation, ContainerTarget target) {
        this(minecraft, navigation, target, new MinecraftContainerOpenHand(minecraft), false, false);
    }

    MinecraftContainerVisit(Minecraft minecraft, NavigationPort navigation, ContainerTarget target,
            MinecraftContainerOpenHand hand) {
        this(minecraft, navigation, target, hand, true, false);
    }

    MinecraftContainerVisit(Minecraft minecraft, NavigationPort navigation, ContainerTarget target,
            MinecraftContainerOpenHand hand, boolean retainHand, boolean reusePosition) {
        this(minecraft, navigation, target, hand, retainHand, reusePosition, false);
    }

    MinecraftContainerVisit(Minecraft minecraft, NavigationPort navigation, ContainerTarget target,
            MinecraftContainerOpenHand hand, boolean retainHand, boolean reusePosition,
            boolean tightApproach) {
        this(minecraft, navigation, target, true, hand, !retainHand, reusePosition, tightApproach, false);
    }

    MinecraftContainerVisit(Minecraft minecraft, NavigationPort navigation,
            ContainerTarget target, boolean avoidPickups, MinecraftContainerOpenHand hand,
            boolean restoreHandOnOpen, boolean reusePosition, boolean tightApproach,
            boolean allowFullInventoryOpenFallback) {
        this.minecraft = minecraft;
        this.navigation = dev.stowling.v2.runtime.TaskTracePorts.wrap(NavigationPort.class,
                navigation);
        this.target = target;
        this.avoidPickups = avoidPickups;
        this.hand = hand;
        this.restoreHandOnOpen = restoreHandOnOpen;
        this.reusePosition = reusePosition;
        this.tightApproach = tightApproach;
        this.allowFullInventoryOpenFallback = allowFullInventoryOpenFallback;
        entrances = new ArrayList<>(target.entrances());
        approach = new ContainerApproach(this.navigation, target.standingArea(), entrances,
                avoidPickups, reusePosition, target.classificationStanding(), tightApproach);
    }

    /** The food task owns navigation and intentionally uses the already selected hand. */
    static MinecraftContainerVisit inPlace(Minecraft minecraft, ContainerTarget target) {
        return new MinecraftContainerVisit(minecraft, target);
    }

    private MinecraftContainerVisit(Minecraft minecraft, ContainerTarget target) {
        this.minecraft = minecraft;
        this.target = target;
        navigation = null;
        entrances = List.of(target.position());
        avoidPickups = false;
        hand = null;
        restoreHandOnOpen = false;
        reusePosition = false;
        tightApproach = false;
        allowFullInventoryOpenFallback = false;
        directDeadline = Instant.now().plusSeconds(5);
    }

    AbstractContainerMenu menu() {
        return menus == null ? null : menus.current();
    }

    MinecraftContainerInteractions.Batch beginBatch() {
        var current = menu();
        if (current == null) throw new IllegalStateException("容器交互会话已失效");
        return new MinecraftContainerInteractions.Batch(minecraft, current);
    }

    void adoptDisplayedMenu() {
        menus = MinecraftVisitMenu.forClient(minecraft);
        menus.observeOpening();
    }

    void closeMenu() {
        if (menus == null) return;
        var menu = requestedOpen() ? menus.observeOpening() : menus.current();
        menus.end();
        if (menu != null) minecraft.player.closeContainer();
    }

    TaskModuleResult openInPlace(boolean screenOpen, BooleanSupplier canOpen, Runnable send) {
        if (!directAttempted) {
            if (screenOpen) {
                return TaskModuleResult.failed("请先关闭当前界面");
            }
            directAttempted = true;
            directDeadline = Instant.now().plusSeconds(5);
            if (canOpen.getAsBoolean()) {
                openRequested = target.position();
                send.run();
            }
        }
        return TaskModuleResult.waiting("等待食物箱界面");
    }

    TaskModuleResult tick() {
        if (directDeadline != null && Instant.now().isAfter(directDeadline)) {
            return TaskModuleResult.failed("打开食物箱超时");
        }
        if (requestedOpen()) {
            if (menus.ready()) {
                if (restoreHandOnOpen) hand.restore();
                return TaskModuleResult.succeeded("已打开容器 " + target.position());
            }
            if (menus.ended()) return TaskModuleResult.failed("容器菜单已关闭或被替换");
        }
        if (directDeadline != null) {
            var point = target.position();
            return openInPlace(minecraft.gui.screen() instanceof AbstractContainerScreen<?>,
                    () -> minecraft.player != null && minecraft.gameMode != null
                            && ContainerStandingAccess.canOpen(minecraft.player, target),
                    () -> useItemOn(new BlockPos(point.x(), point.y(), point.z())));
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
                hand.restore();
                return TaskModuleResult.failed("已到操作位置，但容器未打开 " + target.position());
            }
            openTicks = 0;
            approach = new ContainerApproach(navigation, target.standingArea(), entrances,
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
        NavigationStatus status = approach.tick();
        if (status == NavigationStatus.FAILED) {
            return TaskModuleResult.failed("无法到达容器操作位置 " + target.position());
        }
        if (status == NavigationStatus.NAVIGATING) {
            return TaskModuleResult.waiting("正在前往容器 " + target.position());
        }
        BlockPosition reached = approach.reached();
        BlockPos position = new BlockPos(reached.x(), reached.y(), reached.z());
        if (!minecraft.player.isWithinBlockInteractionRange(position, 0.0D)) {
            hand.restore();
            return TaskModuleResult.failed("最终站位够不到容器 " + reached);
        }
        return openWhenPrepared(reached, minecraft.player::isSecondaryUseActive,
                () -> BuiltInRegistries.BLOCK.getKey(minecraft.level.getBlockState(position).getBlock())
                        .toString(),
                () -> useItemOn(position));
    }

    TaskModuleResult openWhenPrepared(BlockPosition reached, BooleanSupplier sneaking,
            Supplier<String> blockType, Runnable useItemOn) {
        MinecraftContainerOpenHand.Preparation preparation;
        try {
            preparation = hand.prepare(allowFullInventoryOpenFallback);
        } catch (RuntimeException failure) {
            cancelNavigation();
            String message = failure.getMessage();
            return TaskModuleResult.failed(message == null || message.isBlank()
                    ? failure.getClass().getSimpleName() : message);
        }
        if (preparation == MinecraftContainerOpenHand.Preparation.SWITCHING) {
            return TaskModuleResult.waiting("正在切换安全手持槽位以打开容器");
        }
        if (preparation == MinecraftContainerOpenHand.Preparation.FULL_INVENTORY) {
            if (!target.type().equals(blockType.get())) {
                cancelNavigation();
                return TaskModuleResult.failed("目标方块已不是预期容器，已停止满包直接开箱 " + reached);
            }
            if (sneaking.getAsBoolean()) {
                return TaskModuleResult.waiting("等待解除潜行后安全打开容器");
            }
        }
        openRequested = reached;
        useItemOn.run();
        return TaskModuleResult.waiting("等待容器打开 " + openRequested);
    }

    private void useItemOn(BlockPos position) {
        menus = MinecraftVisitMenu.forClient(minecraft);
        dev.stowling.v2.runtime.TaskTrace.event("CALL", "game.useItemOn",
                "openContainer=" + openRequested, 0, false);
        var interaction = minecraft.gameMode.useItemOn(minecraft.player, InteractionHand.MAIN_HAND,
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
        stopNavigation();
        if (hand != null) hand.restore();
    }

    void handOffMenu() {
        menus.end();
        stopNavigation();
    }

    private void stopNavigation() {
        if (approach != null) approach.cancel();
    }
}
