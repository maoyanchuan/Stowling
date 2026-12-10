package dev.stowling.automation;

/** Start once on the client thread. Keep the returned handle until its receipt is terminal. */
public interface WorkstationInteractionPort {
    Batch start(WorkstationInteractionRequest request);

    interface Batch {
        WorkstationInteractionResult poll();
        WorkstationInteractionResult cancel();
    }
}
