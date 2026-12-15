package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.client.automation.RestockWork.Target;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;

/** Group by the materials actually withdrawn, including the roots of multi-step recipes. */
final class RestockGroups {
    private final List<Target> pending = new ArrayList<>();
    private final Map<String,Map<String,Long>> inputs = new HashMap<>();
    private final Map<Set<String>,List<Target>> groups = new LinkedHashMap<>();
    private Map<String,Integer> previous = Map.of();
    private int index;

    void reset(Collection<Target> candidates) {
        pending.clear();
        pending.addAll(candidates);
        inputs.clear();
        previous = Map.of();
    }

    int remaining() { return pending.size(); }
    List<Target> pending() { return List.copyOf(pending); }

    void begin(Map<String,Integer> available) {
        index = 0;
        groups.clear();
        // New ingredients can enable a simpler route. Depletion invalidates only affected recipes.
        if (available.entrySet().stream().anyMatch(e -> e.getValue() > previous.getOrDefault(e.getKey(), 0)))
            inputs.clear();
        else inputs.values().removeIf(needs -> needs.entrySet().stream()
                .anyMatch(e -> available.getOrDefault(e.getKey(), 0) < e.getValue()));
        previous = available;
    }

    boolean complete() { return index == pending.size(); }
    Target candidate() { return pending.get(index); }
    void removeCandidate() { pending.remove(index); }

    boolean reuse() {
        var materials = inputs.get(candidate().item());
        if (materials == null) return false;
        groups.computeIfAbsent(materials.keySet(), ignored -> new ArrayList<>()).add(pending.get(index++));
        return true;
    }

    void include(CraftingPlan plan) {
        inputs.put(candidate().item(), plan.baseMaterials());
        reuse();
    }

    List<Target> take() {
        var selected = groups.entrySet().stream().min(Comparator.comparingInt(
                entry -> entry.getKey().size())).orElseThrow().getValue();
        pending.removeAll(new HashSet<>(selected));
        return selected;
    }

    static List<ContainerTarget> chests(Collection<Target> targets) {
        var result = new ArrayList<ContainerTarget>();
        for (var t : targets) for (var candidate : t.candidates()) {
            result.add(candidate.target());
            result.addAll(candidate.partialDestinations());
        }
        return ContainerTarget.distinct(result);
    }
}
