package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.WorkstationInteractionResult.Residue;
import java.util.List;
import java.util.Map;

/** Cumulative confirmed quantities across all steps. Residues belong to the interrupted step. */
public record CraftingExecutionResult(State state, String reason, int completedSteps, long confirmedCrafts,
        int unconfirmedCrafts, Map<String, Long> consumed, Map<String, Long> products,
        Map<String, Long> byproducts, List<Residue> residues) {
    public enum State { PENDING, SUCCEEDED, FAILED, CANCELLED }

    public CraftingExecutionResult {
        consumed = Map.copyOf(consumed);
        products = Map.copyOf(products);
        byproducts = Map.copyOf(byproducts);
        residues = List.copyOf(residues);
    }
}
