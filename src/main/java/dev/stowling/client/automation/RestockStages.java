package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.client.automation.RestockWork.Target;
import dev.stowling.domain.BlockPosition;
import java.util.*;

/** One cumulative box goal per item and zone. Loose stock never counts towards a box goal. */
final class RestockStages {
    private final List<Integer> thresholds;
    private final Map<Target, Integer> position = new HashMap<>();
    private final Map<Target, Long> priority = new HashMap<>();
    private final Comparator<Target> byStage = Comparator.<Target>comparingLong(priority::get)
            .thenComparingInt(position::get);

    RestockStages(List<Integer> thresholds) {
        this.thresholds = thresholds;
    }

    void recheckAfterPause() {
        priority.clear();
    }

    // Records help order pending visits. Only a live read can authorize a delivery.
    void order(Deque<Target> pending, RestockWork game) {
        var records = new HashMap<BlockPosition, RestockStock>();
        for (var it = pending.iterator(); it.hasNext();) {
            var target = it.next();
            // Until the first visit even a recorded full chest may have been emptied by a player.
            position.putIfAbsent(target, position.size());
            if (priority.computeIfAbsent(target, ignored -> 0L) == 0) continue;
            for (var c : target.candidates()) {
                records.computeIfAbsent(c.target().physicalPosition(), p -> game.recorded(c.target()).orElse(null));
            }
            var choice = choose(target, records, Integer.MAX_VALUE);
            // A new shortage can move an item forward. Only a live read may move it back.
            if (choice.stage() == Long.MAX_VALUE && priority.get(target) == Long.MAX_VALUE) it.remove();
            else priority.merge(target, choice.stage(), Math::min);
        }
        sort(pending);
    }

    private void sort(Deque<Target> pending) {
        var ordered = pending.stream().sorted(byStage).toList();
        pending.clear();
        pending.addAll(ordered);
    }

    boolean ready(Target target, Choice choice, Deque<Target> pending) {
        priority.put(target, choice.stage());
        if (choice.gap() == null) return false;
        if (pending.isEmpty() || byStage.compare(target, pending.getFirst()) <= 0) return true;
        pending.addLast(target);
        sort(pending);
        return false;
    }

    record Choice(long stage, RestockTargets.Gap gap, String reason) {}

    Choice choose(Target target, Map<BlockPosition, RestockStock> reads, int allowance) {
        var all = RestockTargets.assess(target.item(), target.limit(), target.candidates(), allowance, reads);
        long boxed = 0;
        RestockTargets.Room preferred = null;
        for (var room : all.rooms()) {
            if (room.loose() > 0) return select(all, room, 0, room.loose());
            var read = reads.get(room.target().physicalPosition());
            for (var stack : read.stacks()) {
                if (ItemIdentity.isBox(stack.key()) && stack.inside().size() == 1)
                    boxed += (long) stack.count() * stack.inside().getOrDefault(target.item(), 0);
            }
            if (!room.topUps().isEmpty()) {
                if (preferred == null || preferred.topUps().isEmpty()) preferred = room;
            } else if (preferred == null && room.fullBoxes() > 0) preferred = room;
        }
        // An unreadable second chest could already hold the entire quota.
        if (!all.unknown().isEmpty()) return new Choice(0, null, "部分目标箱库存未知，无法确认累计盒数");
        if (preferred != null) {
            for (int stage : thresholds) {
                long missing = (long) stage * 27 * target.limit() - boxed;
                if (missing > 0) return select(all, preferred, stage, missing);
            }
        }
        return new Choice(Long.MAX_VALUE, null, "");
    }

    private static Choice select(RestockTargets.Gap all, RestockTargets.Room room, int stage, long missing) {
        long capacity = Math.min(missing, room.capacity(all.stackLimit()));
        var gap = new RestockTargets.Gap(all.item(), all.stackLimit(), capacity,
                (int) Math.min(capacity, all.wantedItems()), all.reason(), List.of(room), List.of());
        return new Choice(stage, gap, "");
    }
}
