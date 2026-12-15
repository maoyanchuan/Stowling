package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.client.automation.RestockWork.Target;
import dev.stowling.domain.BlockPosition;
import java.util.*;

/** One batch per item and zone. Keep the batch together across individual box receipts. */
final class RestockStages {
    private final List<Integer> thresholds;
    private final RestockCraftQuota quota;
    private final boolean continuous;
    private record Batch(int stage) {}
    private record Rank(int stage, double stacks, int turn, int position, Target target) {}
    private final Map<Target, Batch> active = new IdentityHashMap<>();
    private final Set<Target> finished = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Target, Integer> position = new IdentityHashMap<>();
    private final Map<Target, Integer> turns = new IdentityHashMap<>();
    private final Comparator<Rank> order = Comparator.comparingInt(Rank::stage)
            .thenComparingDouble(Rank::stacks).thenComparingInt(Rank::turn).thenComparingInt(Rank::position);
    private final PriorityQueue<Rank> later = new PriorityQueue<>(order);

    RestockStages(List<Integer> thresholds, RestockCraftQuota quota, boolean continuous) {
        this.thresholds = thresholds;
        this.quota = quota;
        this.continuous = continuous;
    }

    void begin(Deque<Target> pending) {
        position.clear();
        turns.clear();
        later.clear();
        pending.removeIf(finished::contains);
        for (var t : pending) position.put(t, position.size());
    }

    void resume() {
        // A new stocktake after yielding may reveal a more urgent item.
        active.replaceAll((t, b) -> new Batch(-1));
    }
    int deferred() { return later.size(); }
    int total() { return position.size(); }
    void reset() {
        active.clear();
        finished.clear();
        later.clear();
    }
    void release(Deque<Target> pending) {
        if (pending.isEmpty() && !later.isEmpty()) pending.add(later.remove().target());
    }
    void drain(Deque<Target> pending) {
        while (!later.isEmpty()) pending.add(later.remove().target());
    }

    String progress(Target t, int planned) {
        var batch = active.get(t);
        if (batch == null) return "核对交付";
        return (batch.stage() == 0 ? "优先补不足 27 组" : batch.stage() + " 盒阶段")
                + " · 本次计划 " + (planned % (27 * t.limit()) == 0
                        ? planned / (27 * t.limit()) + " 盒" : planned + " 件");
    }

    List<Target> companions(Target t) {
        var candidates = new PriorityQueue<>(later);
        var result = new ArrayList<Target>();
        while (!candidates.isEmpty() && result.size() < 36) {
            var next = candidates.remove();
            if (next.stage() != stage(t) || next.turn() != turns.getOrDefault(t, 0)) break;
            result.add(next.target());
        }
        return result;
    }

    int stage(Target t) { return active.get(t).stage(); }
    void include(Target t, int stage) {
        active.put(t, new Batch(stage));
    }

    private void endBatch(Target t) {
        active.remove(t);
        if (!continuous) finished.add(t);
        turns.merge(t, 1, Integer::sum);
    }

    // Unchecked targets can still be below 27 stacks. Defer later stages without
    // sorting the whole queue. Re-read the chosen target when its turn arrives.
    boolean ready(Target t, Choice choice, Deque<Target> pending) {
        if (choice.gap() == null || finished.contains(t)) return false;
        var batch = active.get(t);
        if (batch != null && batch.stage() < 0) {
            batch = new Batch(choice.stage());
            active.put(t, batch);
        }
        if (batch != null && batch.stage() != choice.stage()) {
            endBatch(t);
            if (finished.contains(t)) return false;
        }
        var rank = new Rank(choice.stage(), 0, turns.getOrDefault(t, 0), position.get(t), t);
        if ((!pending.isEmpty() && (rank.stage() > 0 || rank.turn() > 0))
                || (!later.isEmpty() && order.compare(rank, later.peek()) > 0)) {
            later.add(rank);
            // If this was a recheck of the front item, process the best queued item next.
            release(pending);
            return false;
        }
        active.putIfAbsent(t, new Batch(choice.stage()));
        return true;
    }

    record Choice(int stage, RestockTargets.Gap gap, String reason, long boxRoom, long total) {
        Choice(int stage, RestockTargets.Gap gap, String reason) { this(stage, gap, reason, 0, 0); }
    }

    private Rank craftRank(Target t, Choice choice) {
        return new Rank(choice.stage(), (double) choice.total() / t.limit(),
                turns.getOrDefault(t, 0), position.get(t), t);
    }

    // Rank from the cache only. An incomplete record needs a visit before it can be ruled out.
    void queueCraft(Target t, Map<BlockPosition, RestockStock> reads) {
        if (finished.contains(t)) return;
        if (quota.available(t) == 0) return;
        var choice = chooseCraft(t, reads);
        if (choice.gap() != null || !choice.reason().isEmpty()) later.add(craftRank(t, choice));
    }

    boolean readyToCraft(Target t, Choice choice) {
        if (choice.gap() == null || finished.contains(t)) return false;
        var rank = craftRank(t, choice);
        if (!later.isEmpty() && order.compare(rank, later.peek()) > 0) {
            later.add(rank);
            return false;
        }
        active.put(t, new Batch(choice.stage()));
        return true;
    }

    Choice choose(Target t, Map<BlockPosition, RestockStock> reads) {
        return choose(t, reads, false);
    }

    Choice chooseCraft(Target t, Map<BlockPosition, RestockStock> reads) {
        return choose(t, reads, true);
    }

    private Choice choose(Target t, Map<BlockPosition, RestockStock> reads, boolean craft) {
        if (finished.contains(t)) return new Choice(0, null, "");
        var batch = active.get(t);
        int allowance = craft ? quota.available(t) : Integer.MAX_VALUE;
        int size = 27 * t.limit();
        var all = RestockTargets.assess(t.item(), t.limit(), t.candidates(), allowance, reads);
        long boxed = 0, loose = 0;
        RestockTargets.Room preferred = null, shelf = null;
        for (var room : all.rooms()) {
            if (room.loose() > 0 && shelf == null) shelf = room;
            var read = reads.get(room.target().physicalPosition());
            for (var stack : read.stacks()) {
                if (stack.key().equals(t.item())) loose += stack.count();
                if (ItemIdentity.isBox(stack.key()) && stack.inside().size() == 1)
                    boxed += (long) stack.count() * stack.inside().getOrDefault(t.item(), 0);
            }
            if (!room.topUps().isEmpty()) {
                if (preferred == null || preferred.topUps().isEmpty()) preferred = room;
            } else if (preferred == null && room.fullBoxes() > 0) preferred = room;
        }
        long total = loose + boxed;
        if (craft) {
            int stage = 0;
            if (total >= size) {
                stage = thresholds.getLast();
                for (int goal : thresholds) if (total < (long) goal * size) { stage = goal; break; }
            }
            long room = all.unknown().isEmpty() ? Math.max(0, (long) thresholds.getLast() * size - boxed) : 0;
            if (shelf != null) return select(all, shelf, stage, shelf.loose(), room, total);
            if (!all.unknown().isEmpty()) return new Choice(0, null, "部分目标箱库存未知，无法确认累计盒数");
            if (preferred == null || room == 0) return new Choice(0, null, "");
            return select(all, preferred, stage, room, room, total);
        }
        boolean low = total < size || batch != null && batch.stage() == 0;
        int stage = 0;
        long missing = 0;
        for (int goal : thresholds) {
            missing = (long) goal * size - boxed;
            if (missing > 0) {
                stage = low && goal == thresholds.getFirst() ? 0 : goal;
                break;
            }
        }
        if (!continuous && batch != null && batch.stage() >= 0 && batch.stage() != stage)
            return new Choice(0, null, "");
        if (shelf != null) return select(all, shelf, stage, shelf.loose(),
                all.unknown().isEmpty() ? Math.max(0, missing) : 0, total);
        if (!all.unknown().isEmpty()) return new Choice(0, null, "部分目标箱库存未知，无法确认累计盒数");
        if (preferred == null || missing <= 0) return new Choice(0, null, "");
        return select(all, preferred, stage, missing, missing, total);
    }

    private static Choice select(RestockTargets.Gap all, RestockTargets.Room room, int stage, long missing, long boxRoom, long total) {
        long capacity = Math.min(missing, room.capacity(all.stackLimit()));
        var gap = new RestockTargets.Gap(all.item(), all.stackLimit(), capacity,
                (int) Math.min(capacity, all.wantedItems()), all.reason(), List.of(room), List.of());
        return new Choice(stage, gap, "", boxRoom, total);
    }
}
