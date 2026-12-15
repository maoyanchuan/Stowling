package dev.stowling.client.automation;

import java.util.Map;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.automation.ContainerTarget;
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
    private final List<BlockPosition> entrances;
    private MinecraftVisitMenu menus;
    private BlockPosition openRequested;
    private int openTicks;
    private int visitTicks;
    private String expectedBlockType;

    MinecraftContainerVisit(Minecraft minecraft, ContainerTarget target) {
        this.minecraft = minecraft;
        this.target = target;
        expectedBlockType = target.type();
        entrances = new ArrayList<>(target.entrances());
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

    private TaskModuleResult openFailure(String message) {
        dev.stowling.v2.runtime.TaskTrace.event("CAUSE", "container.open",
                message + "，目标=" + target.position() + "，入口=" + openRequested
                        + "，等待刻数=" + visitTicks + "，打开等待=" + openTicks);
        return TaskModuleResult.failed(message);
    }

    TaskModuleResult tick() {
        if (requestedOpen()) {
            if (menus.ready()) {
                return TaskModuleResult.succeeded("已打开容器 " + target.position());
            }
            if (menus.ended()) return openFailure("容器菜单已关闭或被替换");
        }
        if (minecraft.player == null || minecraft.gameMode == null || minecraft.level == null
                || ++visitTicks > VISIT_TIMEOUT_TICKS) {
            return openFailure("容器访问中断或超时 " + target.position());
        }
        if (openRequested != null) {
            if (menu() != null) return TaskModuleResult.waiting("等待容器槽位同步");
            if (++openTicks <= OPEN_TIMEOUT_TICKS) {
                return TaskModuleResult.waiting("等待容器打开 " + openRequested);
            }
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "container.retry",
                    "打开超时，入口=" + openRequested + "，其他入口数=" + (entrances.size() - 1));
            entrances.remove(openRequested);
            if (entrances.isEmpty()) {
                return openFailure("容器未打开 " + target.position());
            }
            openTicks = 0;
            openRequested = null;
        }
        return openReachable(point -> minecraft.player.isWithinBlockInteractionRange(
                new BlockPos(point.x(), point.y(), point.z()), 0.0D), this::openFromHere);
    }

    TaskModuleResult openReachable(java.util.function.Predicate<BlockPosition> withinReach,
            java.util.function.Function<BlockPosition, TaskModuleResult> open) {
        for (BlockPosition entrance : entrances) {
            if (withinReach.test(entrance)) {
                return open.apply(entrance);
            }
        }
        dev.stowling.v2.runtime.TaskTrace.event("CAUSE", "container.reach", "当前位置够不到入口 " + entrances);
        return new TaskModuleResult(TaskModuleState.FAILED,
                "当前位置够不到容器 " + target.position(), Map.of(), target.position());
    }

    private TaskModuleResult openFromHere(BlockPosition reached) {
        BlockPos position = new BlockPos(reached.x(), reached.y(), reached.z());
        if (minecraft.gui.screen() != null) {
            if (!minecraft.player.containerMenu.getCarried().isEmpty()) {
                return TaskModuleResult.waiting("等待鼠标上的物品归位");
            }
            dev.stowling.v2.runtime.TaskTrace.event("CALL", "game.closeContainer",
                    "reason=open-next-container", 0, false);
            minecraft.player.closeContainer();
            return TaskModuleResult.waiting("正在关闭上一容器");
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
            return openFailure("目标方块不匹配 " + reached + "，预期 " + expectedBlockType + "，实际 " + actualType);
        }
        if (sneaking) return TaskModuleResult.waiting("等待解除潜行后打开容器");
        openRequested = reached;
        interact.accept(InteractionHand.MAIN_HAND);
        return TaskModuleResult.waiting("等待容器打开 " + openRequested);
    }

    MinecraftContainerVisit reopen() {
        var next = new MinecraftContainerVisit(minecraft, target);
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

    void handOffMenu() {
        menus.end();
    }
}
