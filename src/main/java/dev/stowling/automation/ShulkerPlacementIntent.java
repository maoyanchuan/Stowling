package dev.stowling.automation;

import java.util.OptionalInt;

/** One placement click, including the inventory observation made before sending it. */
public final class ShulkerPlacementIntent {
    public enum State { PLANNED, CLICK_SENT, CONFIRMED_PLACED }
    private State state = State.PLANNED;
    private int before;

    public State state() { return state; }

    public void sent(int observedCount) {
        if (state != State.PLANNED || observedCount < 1) throw new IllegalStateException("Invalid placement click");
        before = observedCount;
        state = State.CLICK_SENT;
    }

    public boolean settle(boolean blockPlaced, OptionalInt observedCount, Runnable debit) {
        if (state == State.CLICK_SENT && blockPlaced && observedCount.isPresent()
                && observedCount.getAsInt() == before - 1) {
            debit.run();
            state = State.CONFIRMED_PLACED;
        }
        return state == State.CONFIRMED_PLACED;
    }
}
