package dev.stowling.client.automation;

import dev.stowling.automation.ItemIdentity;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

/** One acknowledgement barrier for a wave of exact-component keys, including different boxes. */
final class StorageTransferBatchConfirmation {
    private final Map<String, ContainerItemCounts> before;
    private final Map<String, StorageTransferConfirmation> confirmations;
    private final Map<String, Integer> planned;
    private final boolean withdraw;
    private final boolean emptyBoxSupply;
    private final boolean emptyBoxReturn;

    StorageTransferBatchConfirmation(Map<String, ContainerItemCounts> before, Map<String, Integer> moved,
            boolean withdraw, boolean emptyBoxSupply) {
        this(before, moved, withdraw, emptyBoxSupply, false);
    }

    StorageTransferBatchConfirmation(Map<String, ContainerItemCounts> before, Map<String, Integer> moved,
            boolean withdraw, boolean emptyBoxSupply, boolean emptyBoxReturn) {
        this(before, moved, withdraw, emptyBoxSupply, emptyBoxReturn, false);
    }

    StorageTransferBatchConfirmation(Map<String, ContainerItemCounts> before, Map<String, Integer> moved,
            boolean withdraw, boolean emptyBoxSupply, boolean emptyBoxReturn, boolean useNamedEmptyBoxes) {
        if (emptyBoxReturn && (withdraw || emptyBoxSupply
                || moved.keySet().stream().anyMatch(key -> !ItemIdentity.isEmptyBox(key, useNamedEmptyBoxes)))) {
            throw new IllegalArgumentException("背包服务器回执仅用于归还空潜影盒");
        }
        this.before = Map.copyOf(before);
        this.planned = Map.copyOf(moved);
        this.withdraw = withdraw;
        this.emptyBoxSupply = emptyBoxSupply;
        this.emptyBoxReturn = emptyBoxReturn;
        Map<String, StorageTransferConfirmation> result = new LinkedHashMap<>();
        moved.forEach((key, count) -> {
            ContainerItemCounts counts = before.get(key);
            result.put(key, emptyBoxSupply
                    ? StorageTransferConfirmation.emptyBoxSupply(counts.player())
                    : StorageTransferConfirmation.exact(counts.player(), counts.container(),
                            withdraw ? count : -count));
        });
        confirmations = Map.copyOf(result);
    }

    boolean matches(ToIntFunction<String> player, ToIntFunction<String> container,
            ToLongFunction<String> pickups, boolean cursorEmpty) {
        return cursorEmpty && confirmations.entrySet().stream().allMatch(entry ->
                entry.getValue().matches(player.applyAsInt(entry.getKey()),
                        pickups.applyAsLong(entry.getKey()) - before.get(entry.getKey()).pickups(),
                        true, () -> container.applyAsInt(entry.getKey())));
    }

    boolean matchesServerContainer(ToIntFunction<String> container, boolean cursorEmpty) {
        return cursorEmpty && confirmations.entrySet().stream().allMatch(entry ->
                entry.getValue().matchesServerContainer(true, container.applyAsInt(entry.getKey())));
    }

    record Interrupted(Map<String, Integer> accepted, Map<String, Integer> unconfirmed) {}

    /** An intermediate reply proves movement, but cannot establish that the rest was rejected. */
    Interrupted interrupted(java.util.function.Function<String, ContainerItemCounts> now,
            boolean cursorEmpty, boolean finalReply) {
        Map<String, Integer> accepted = new LinkedHashMap<>();
        Map<String, Integer> unconfirmed = new LinkedHashMap<>();
        planned.forEach((key, sent) -> {
            var observed = cursorEmpty ? before.get(key).confirmedMovement(now.apply(key), sent, withdraw)
                    : java.util.OptionalInt.empty();
            int moved = observed.orElse(0);
            if (moved > 0) accepted.put(key, moved);
            if (moved < sent && (!finalReply || observed.isEmpty())) unconfirmed.put(key, sent - moved);
        });
        return new Interrupted(Map.copyOf(accepted), Map.copyOf(unconfirmed));
    }

    boolean hasContainerProgress(ToIntFunction<String> container) {
        return !emptyBoxSupply && before.entrySet().stream().anyMatch(entry ->
                (container.applyAsInt(entry.getKey()) - entry.getValue().container())
                        * (withdraw ? -1 : 1) > 0);
    }

    boolean requiresServerSnapshot(boolean serverReread) {
        return emptyBoxReturn && !serverReread;
    }

    /** Only call after reopening the original container and receiving its complete slot packet. */
    Optional<Map<String, Integer>> acceptedServerPlayerSnapshot(ToIntFunction<String> player,
            ToLongFunction<String> pickups, boolean cursorEmpty, boolean serverReread) {
        if (!emptyBoxReturn || !cursorEmpty || !serverReread) return Optional.empty();
        Map<String, Integer> accepted = new LinkedHashMap<>();
        for (var entry : planned.entrySet()) {
            var previous = before.get(entry.getKey());
            long pickedUp = pickups.applyAsLong(entry.getKey()) - previous.pickups();
            long outgoing = (long) previous.player() - player.applyAsInt(entry.getKey()) + pickedUp;
            if (pickedUp < 0 || outgoing < 0 || outgoing > entry.getValue()) {
                return Optional.empty();
            }
            if (outgoing > 0) accepted.put(entry.getKey(), (int) outgoing);
        }
        return Optional.of(Map.copyOf(accepted));
    }

    Optional<Map<String, Integer>> acceptedServerSnapshot(ToIntFunction<String> container,
            boolean cursorEmpty) {
        if (!cursorEmpty || emptyBoxSupply) return Optional.empty();
        Map<String, Integer> accepted = new LinkedHashMap<>();
        for (var entry : planned.entrySet()) {
            int delta = (container.applyAsInt(entry.getKey())
                    - before.get(entry.getKey()).container())
                    * (withdraw ? -1 : 1);
            if (delta < 0 || delta > entry.getValue()) return Optional.empty();
            if (delta > 0) accepted.put(entry.getKey(), delta);
        }
        return Optional.of(Map.copyOf(accepted));
    }
}
