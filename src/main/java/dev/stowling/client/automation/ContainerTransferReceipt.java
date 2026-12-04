package dev.stowling.client.automation;

import java.util.LinkedHashMap;
import java.util.Map;

/** Confirmed movements in one direction during one request, including across menu reopens. */
final class ContainerTransferReceipt {
    private final Map<String, Integer> confirmed = new LinkedHashMap<>();

    Map<String, Integer> confirmed() {
        return Map.copyOf(confirmed);
    }

    Batch beginBatch() {
        return new Batch();
    }

    final class Batch {
        private boolean settled;

        /** Returns only the newly booked amounts so account callbacks can consume them once. */
        Map<String, Integer> settle(Map<String, Integer> accepted) {
            if (settled) return Map.of();
            settled = true;
            accepted.forEach((key, count) -> confirmed.merge(key, count, Math::addExact));
            return Map.copyOf(accepted);
        }
    }
}
