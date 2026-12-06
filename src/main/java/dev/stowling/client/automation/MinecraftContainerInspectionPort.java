package dev.stowling.client.automation;

import dev.stowling.automation.ContainerInspectionPort;
import dev.stowling.automation.ContainerInspectionResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.Objects;
import net.minecraft.client.Minecraft;

final class MinecraftContainerInspectionPort implements ContainerInspectionPort {
    private final Minecraft minecraft;
    private final ClientActionScheduler scheduler;
    private final NavigationPort navigation;
    private final boolean reusePosition;
    private MinecraftContainerVisit active;

    public MinecraftContainerInspectionPort(Minecraft minecraft, ClientActionScheduler scheduler,
            NavigationPort navigation) {
        this(minecraft, scheduler, navigation, false);
    }

    private MinecraftContainerInspectionPort(Minecraft minecraft, ClientActionScheduler scheduler,
            NavigationPort navigation, boolean reusePosition) {
        this.minecraft = Objects.requireNonNull(minecraft, "minecraft");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
        this.navigation = Objects.requireNonNull(navigation, "navigation");
        this.reusePosition = reusePosition;
    }

    @Override
    public ContainerInspectionPort openReadSession() {
        return new MinecraftContainerInspectionPort(minecraft, scheduler, navigation, true);
    }

    @Override
    public ContainerInspectionResult startInspection(ContainerTarget target) {
        return startInspection(target, false);
    }

    @Override
    public ContainerInspectionResult startInspection(ContainerTarget target,
            boolean tightApproach) {
        if (!scheduler.isClientThread()) {
            return ContainerInspectionResult.failed("容器检查必须在客户端线程执行");
        }
        if (active != null) {
            return ContainerInspectionResult.failed("已有容器检查正在进行");
        }
        active = new MinecraftContainerVisit(minecraft, navigation, target, reusePosition, tightApproach);
        return ContainerInspectionResult.pending("准备前往容器");
    }

    @Override
    public ContainerInspectionResult pollInspection() {
        if (!scheduler.isClientThread()) {
            return ContainerInspectionResult.failed("容器检查必须在客户端线程执行");
        }
        if (active == null) {
            return ContainerInspectionResult.failed("当前没有容器检查操作");
        }
        TaskModuleResult result = active.tick();
        if (result.state() == TaskModuleState.FAILED) {
            cancelInspection();
            return ContainerInspectionResult.failed(result.message());
        }
        if (result.state() != TaskModuleState.SUCCEEDED) {
            return ContainerInspectionResult.pending(result.message());
        }
        var menu = active.menu();
        if (menu == null || MinecraftContainerInteractions.slots(menu, false).isEmpty()) {
            cancelInspection();
            return ContainerInspectionResult.failed("容器界面没有可读取的槽位");
        }
        var itemIds = MinecraftContainerInteractions.itemIds(menu);
        var counts = MinecraftContainerInteractions.serverCounts(menu, MinecraftContainerInteractions.slots(menu, false));
        active.closeMenu();
        active = null;
        return new ContainerInspectionResult(dev.stowling.automation.ContainerTransferState.SUCCEEDED, itemIds,
                "已读取容器", java.util.Optional.of(counts));
    }

    @Override
    public boolean cancelApproach() {
        if (active.requestedOpen()) return false;
        cancelInspection();
        return true;
    }

    @Override
    public void cancelInspection() {
        if (!scheduler.isClientThread()) {
            scheduler.execute(this::cancelInspection);
            return;
        }
        if (active != null) {
            active.cancelNavigation();
            active.closeMenu();
            active = null;
        }
    }

}
