package dev.stowling.automation;

import java.util.List;
import java.util.Map;

/** A craft is confirmed when the server consumes its inputs and hands over the result.
 * Product and remainder counts track separate, confirmed placements in the player's inventory. */
public record WorkstationInteractionResult(State state, String reason, int requestedCrafts,
        int confirmedCrafts, int remainingCrafts, int unconfirmedCrafts, Map<String, Integer> consumed,
        Map<String, Integer> products, Map<String, Integer> byproducts, List<Residue> residues) {
    public enum State { PENDING, SUCCEEDED, FAILED, CANCELLED }

    /** Zero-based input cell. CURSOR denotes the carried stack. */
    public record Residue(int cell, String itemKey, int count) {
        public static final int CURSOR = -1;
    }

    public WorkstationInteractionResult {
        if (confirmedCrafts < 0 || remainingCrafts < 0 || unconfirmedCrafts < 0
                || (long) confirmedCrafts + remainingCrafts + unconfirmedCrafts != requestedCrafts) {
            throw new IllegalArgumentException("工作站合成次数不守恒");
        }
        consumed = Map.copyOf(consumed);
        products = Map.copyOf(products);
        byproducts = Map.copyOf(byproducts);
        residues = List.copyOf(residues);
    }
}
