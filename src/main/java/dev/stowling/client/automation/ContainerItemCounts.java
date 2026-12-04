package dev.stowling.client.automation;

import java.util.OptionalInt;

/** Server counts for one exact item key plus the pickup total at the same observation. */
record ContainerItemCounts(int player, int container, long pickups) {
    OptionalInt confirmedWithdrawal(ContainerItemCounts now, int sent) {
        return confirmedMovement(now, sent, true);
    }

    OptionalInt confirmedMovement(ContainerItemCounts now, int sent, boolean withdraw) {
        int removed = withdraw ? container - now.container : now.container - container;
        long pickedUp = now.pickups - pickups;
        long gained = (long) now.player - player - pickedUp;
        long moved = withdraw ? gained : -gained;
        return pickedUp >= 0 && removed >= 0 && removed <= sent && moved == removed
                ? OptionalInt.of(removed) : OptionalInt.empty();
    }
}
