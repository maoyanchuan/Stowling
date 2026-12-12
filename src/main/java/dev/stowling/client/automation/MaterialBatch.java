package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.runtime.modules.TaskProgress;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** A continuation keeps its progress object. A new manual run always has a different one. */
final class MaterialBatch {
    private static final Map<TaskProgress, MaterialBatch> BATCHES = new WeakHashMap<>();
    final Map<String, Map<String, Integer>> boxContents = new LinkedHashMap<>();

    static synchronized MaterialBatch of(TaskProgress progress) {
        return BATCHES.computeIfAbsent(progress, ignored -> new MaterialBatch());
    }

    Map<String, Integer> delivered(TaskRunWorkspace workspace, List<ContainerTarget> targets) {
        var result = new LinkedHashMap<String, Integer>();
        for (var target : targets) {
            var position = workspace.warehouse().position(target);
            workspace.progress().deliveredTo(position).forEach((key, count) -> {
                var contents = boxContents.get(key);
                if (contents == null) result.merge(ItemIdentity.base(key), count, Math::addExact);
                else contents.forEach((id, amount) ->
                        result.merge(id, Math.multiplyExact(amount, count), Math::addExact));
            });
        }
        return result;
    }
}
