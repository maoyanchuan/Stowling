package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;

/** Deposits one exact request in the supplied order. Each visit receives only confirmed outstanding stock. */
public final class WarehouseDepositRange<V extends ContainerTransferVisit> implements TaskModuleExecutor {
    public interface Visit extends ContainerTransferVisit {}

    private final Map<String, Integer> confirmed = new LinkedHashMap<>();
    private final List<ContainerTarget> targets;
    private final BiFunction<ContainerTarget, Map<String, Integer>, V> open;
    private final BiConsumer<V, TaskModuleResult> observe;
    private final boolean skipFailed;
    private final Map<ContainerTarget, ContainerTransferResult> details = new LinkedHashMap<>();
    private Map<String, Integer> remaining;
    private int next;
    private final NavigationPort navigation;
    private TaskModuleExecutor visit;
    private V active;
    private boolean stopping;
    private TaskModuleResult terminal;

    public WarehouseDepositRange(List<ContainerTarget> targets, Map<String, Integer> requested,
            boolean skipFailed, BiFunction<ContainerTarget, Map<String, Integer>, V> open,
            BiConsumer<V, TaskModuleResult> observe) {
        this(null, targets, requested, skipFailed, open, observe);
    }

    public WarehouseDepositRange(NavigationPort navigation, List<ContainerTarget> targets,
            Map<String, Integer> requested, boolean skipFailed,
            BiFunction<ContainerTarget, Map<String, Integer>, V> open,
            BiConsumer<V, TaskModuleResult> observe) {
        this.navigation = navigation;
        this.targets = ContainerTarget.distinct(targets);
        this.remaining = Map.copyOf(requested);
        this.open = open;
        this.observe = observe;
        this.skipFailed = skipFailed;
    }

    @Override
    public TaskModuleResult start() {
        return tick();
    }

    @Override
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (active == null) {
            if (stopping || remaining.isEmpty() || next == targets.size()) {
                terminal = TaskModuleResult.succeeded("本次储存范围已办理完成");
                return terminal;
            }
            active = open.apply(targets.get(next++), remaining);
            visit = navigation == null ? active : new WarehouseVisit(navigation, active.target(), () -> active);
        }
        var result = visit.tick();
        if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
        observe.accept(active, result);
        var left = new LinkedHashMap<>(remaining);
        var moved = active.transferred();
        moved.forEach((key, count) -> confirmed.merge(key, count, Math::addExact));
        moved.forEach((key, count) -> left.compute(key, (ignored, requested) ->
                requested.equals(count) ? null : requested - count));
        var state = result.state() == TaskModuleState.FAILED ? ContainerTransferState.FAILED
                : ContainerTransferState.SUCCEEDED;
        var receipt = new ContainerTransferResult(state, result.message(), left, moved, result.unconfirmed());
        details.put(active.target(), receipt);
        remaining = receipt.remaining();
        active = null;
        if (!result.unconfirmed().isEmpty() || state == ContainerTransferState.FAILED && !skipFailed) {
            terminal = result;
            return terminal;
        }
        return TaskModuleResult.running("已结算当前容器");
    }

    public Map<String, Integer> confirmed() {
        return Map.copyOf(confirmed);
    }

    public Map<String, Integer> remaining() {
        return remaining;
    }

    public Map<ContainerTarget, ContainerTransferResult> details() {
        return java.util.Collections.unmodifiableMap(details);
    }

    @Override
    public void requestStop() {
        stopping = true;
        if (active != null) visit.requestStop();
    }

    @Override
    public boolean safeToStop() {
        return active == null;
    }

    @Override
    public void cancel() {
        stopping = true;
        if (active != null) visit.cancel();
    }
}
