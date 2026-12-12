package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.List;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

/** Single visit: keep the inspected menu for the deposit, rejecting unrelated contents. */
final class CheckedDeposit implements MinecraftContainerModule.StorageRequest {
    private final MinecraftContainerModule.Storage requests;
    private final MinecraftStorageSession session;
    private final Map<String, Integer> wanted;
    private final TaskRunWorkspace workspace;
    private MinecraftContainerModule.StorageRequest active;
    private boolean depositing;
    private boolean stopping;
    private TaskModuleResult terminal;

    CheckedDeposit(Minecraft client, TaskRunWorkspace workspace, MinecraftContainerModule.Storage requests,
            ContainerTarget target, Map<String, Integer> wanted) {
        this.requests = requests;
        this.workspace = workspace;
        this.session = new MinecraftStorageSession(client);
        this.wanted = wanted;
        this.active = requests.read(target, session);
    }

    static boolean accepts(Map<String, Integer> contents, Map<String, Integer> delivered) {
        return contents.entrySet().stream().allMatch(e -> e.getValue() <= delivered.getOrDefault(e.getKey(), 0));
    }

    public ContainerTarget target() { return active.target(); }
    public List<ItemStack> contents() { return active.contents(); }
    public boolean hasFinalObservation() { return active.hasFinalObservation(); }
    public Map<String, Integer> transferred() { return active.transferred(); }
    public Map<String, Integer> remaining() { return depositing ? active.remaining() : wanted; }
    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        try {
            var result = active.tick();
            if (!depositing && !stopping && result.state() == TaskModuleState.SUCCEEDED) {
                var delivered = workspace.progress().deliveredTo(workspace.warehouse().position(target()));
                if (!hasFinalObservation() || !accepts(CacheSnapshot.from(contents()).counts(), delivered)) {
                    return terminal = TaskModuleResult.failed("箱内有其他物品，已跳过");
                }
                active = requests.transfer(target(), wanted, false, session);
                depositing = true;
                result = active.start();
            }
            if (result.state() == TaskModuleState.WAITING || result.state() == TaskModuleState.RUNNING) return result;
            return terminal = result;
        } catch (RuntimeException e) {
            session.close();
            throw e;
        } finally {
            if (terminal != null) session.close();
        }
    }

    public void requestStop() { stopping = true; active.requestStop(); }
    public void cancel() { requestStop(); }
    public boolean safeToStop() { return terminal != null || active.safeToStop(); }
}
