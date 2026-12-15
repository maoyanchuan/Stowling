package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import dev.stowling.client.automation.RestockWork.Target;
import dev.stowling.domain.BlockPosition;
import java.util.*;

/** One batch per item and zone. Keep the batch together across individual box receipts. */
final class RestockStages {
    private final List<Integer> thresholds;
    private final int boxes;
    private final boolean continuous;
    private record Batch(int stage, int left, boolean crafting) {
        Batch atStage(int current) { return new Batch(current, left, crafting); }
    }
    private record Rank(int stage, double stacks, int turn, int position, Target target) {}
    private final Map<Target, Batch> active = new IdentityHashMap<>();
    private final Set<Target> finished = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Target, Integer> position = new IdentityHashMap<>();
    private final Map<Target, Integer> turns = new IdentityHashMap<>();
    private final Comparator<Rank> order = Comparator.comparingInt(Rank::stage)
            .thenComparingDouble(Rank::stacks).thenComparingInt(Rank::turn).thenComparingInt(Rank::position);
    private final PriorityQueue<Rank> later = new PriorityQueue<>(order);
    private boolean reachedLimit;

    RestockStages(List<Integer> thresholds, int boxes, boolean continuous) {
        this.thresholds = thresholds;
        this.boxes = boxes;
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
        active.replaceAll((t, b) -> b.atStage(-1));
    }
    int deferred() { return later.size(); }
    int total() { return position.size(); }
    boolean reachedLimit() { return reachedLimit; }
    void release(Deque<Target> pending) {
        if (pending.isEmpty() && !later.isEmpty()) pending.add(later.remove().target());
    }
    void drain(Deque<Target> pending) {
        while (!later.isEmpty()) pending.add(later.remove().target());
    }

    private int allowance(Target t) {
        return (int)Math.min(Integer.MAX_VALUE, (long)boxes * 27 * t.limit());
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

    int remaining(Target t) { return active.get(t).left(); }
    int stage(Target t) { return active.get(t).stage(); }
    void include(Target t, int stage) {
        active.compute(t, (key, batch) -> batch == null ? new Batch(stage, allowance(t), false) : batch.atStage(stage));
    }

    void delivered(Target t, int count) {
        if (count <= 0) return;
        var batch = active.get(t);
        int left = batch.left() - count;
        if (left > 0) active.put(t, new Batch(batch.stage(), left, batch.crafting()));
        else {
            reachedLimit = true;
            endBatch(t);
        }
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
            batch = batch.atStage(choice.stage());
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
        active.putIfAbsent(t, new Batch(choice.stage(), allowance(t), false));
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
        // A few ready stacks do not reduce the size of the first production run.
        var batch = active.get(t);
        if (batch != null && !batch.crafting()) active.remove(t);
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
        active.compute(t, (key, batch) -> new Batch(choice.stage(), batch == null ? allowance(t) : batch.left(), true));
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
        int allowance = batch == null ? allowance(t) : batch.left();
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
        if (batch != null && batch.stage() >= 0 && batch.stage() != stage) {
            if (!continuous) return new Choice(0, null, "");
            allowance = allowance(t);
            all = RestockTargets.assess(t.item(), t.limit(), t.candidates(), allowance, reads);
        }
        if (shelf != null) return select(all, shelf, stage, shelf.loose(),
                all.unknown().isEmpty() ? Math.max(0, missing) : 0, total);
        if (!all.unknown().isEmpty()) return new Choice(0, null, "部分目标箱库存未知，无法确认累计盒数");
        if (preferred == null || missing <= 0) return new Choice(0, null, "");
        // A mixed shelf can need just a few loose stacks. Send the remaining
        // whole boxes together, without exceeding the current cumulative goal.
        if (preferred.unpackedSpace() == 0 && preferred.partialDestination() == null
                && allowance % size != 0 && missing >= size) {
            int rounded = (int)Math.min(Integer.MAX_VALUE, Math.ceilDiv((long)allowance, size) * size);
            all = RestockTargets.assess(t.item(), t.limit(), t.candidates(), rounded, reads);
        }
        return select(all, preferred, stage, missing, missing, total);
    }

    private static Choice select(RestockTargets.Gap all, RestockTargets.Room room, int stage, long missing, long boxRoom, long total) {
        long capacity = Math.min(missing, room.capacity(all.stackLimit()));
        var gap = new RestockTargets.Gap(all.item(), all.stackLimit(), capacity,
                (int) Math.min(capacity, all.wantedItems()), all.reason(), List.of(room), List.of());
        return new Choice(stage, gap, "", boxRoom, total);
    }
}
