package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/** Reads the permitted destinations and determines what can be credited to a delivery. */
final class WarehouseDeliveryCheck {
    enum Policy { COUNT_CONTENTS, SEPARATE, APPEND }
    record Plan(List<ContainerTarget> allowed, Map<String, Integer> existing,
                Map<String, Integer> remaining, Map<BlockPosition, Boolean> changed) {
        boolean needsSpace() { return allowed.isEmpty() && !remaining.isEmpty(); }
    }

    private final TaskRunWorkspace workspace;
    private final Policy policy;
    private final List<ContainerTarget> targets;
    private final Map<String, Integer> credited = new LinkedHashMap<>();
    private final WarehouseModule.Stocktake check;

    WarehouseDeliveryCheck(WarehouseModule inventory, TaskRunWorkspace workspace, Policy policy,
            List<ContainerTarget> targets, Map<BlockPosition, Map<String, Integer>> delivered) {
        this.workspace = workspace;
        this.policy = policy;
        this.targets = targets;
        var stock = workspace.warehouse();
        var missing = new LinkedHashSet<>(delivered.keySet());
        targets.forEach(target -> missing.remove(stock.position(target)));
        if (!missing.isEmpty()) throw new IllegalStateException("交付箱已消失，请核对 " + missing);
        delivered.values().forEach(items -> items.forEach((id, n) -> credited.merge(id, n, Math::addExact)));
        // A resumed delivery must check the physical bins even when its credit is based on receipts.
        var inspect = !delivered.isEmpty() ? targets : switch (policy) {
            case COUNT_CONTENTS -> targets;
            case APPEND -> List.<ContainerTarget>of();
            case SEPARATE -> inventory.inspectionsBeforeCheckedDeposit(targets);
        };
        check = inventory.stocktake(inspect);
    }

    WarehouseModule.Stocktake inspection() { return check; }

    Plan plan(Map<String, Integer> required) {
        var totals = check.totals();
        var available = policy == Policy.COUNT_CONTENTS ? totals : credited;
        var existing = new LinkedHashMap<String, Integer>();
        var remaining = new LinkedHashMap<String, Integer>();
        required.forEach((id, wanted) -> {
            int count = available.getOrDefault(id, 0);
            existing.put(id, count);
            if (count < wanted) remaining.put(id, wanted - count);
        });
        var allowed = new ArrayList<ContainerTarget>();
        var changed = new LinkedHashMap<BlockPosition, Boolean>();
        for (var target : targets) {
            if (policy == Policy.SEPARATE) {
                var position = workspace.warehouse().position(target);
                var expected = workspace.progress().deliveredTo(position);
                var actual = workspace.warehouse().contents(target).orElseThrow();
                boolean accepts = CheckedDeposit.accepts(actual, expected);
                if (!expected.isEmpty() && !expected.equals(actual)) changed.put(position, accepts);
                if (!accepts) continue;
            }
            allowed.add(target);
        }
        return new Plan(List.copyOf(allowed), Collections.unmodifiableMap(existing),
                Collections.unmodifiableMap(remaining), Collections.unmodifiableMap(changed));
    }
}
