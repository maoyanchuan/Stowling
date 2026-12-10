package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import java.util.Map;
import java.util.Objects;

public record CraftingExecutionRequest(CraftingRecipeSnapshot snapshot, CraftingPlan plan,
        Map<WorkstationType, Station> stations, PlayerInventoryAccount account, int batchLimit) {
    public CraftingExecutionRequest {
        Objects.requireNonNull(snapshot);
        Objects.requireNonNull(plan);
        stations = Map.copyOf(stations);
        Objects.requireNonNull(account);
        if (batchLimit < 1) throw new IllegalArgumentException("单批上限必须大于零");
    }

    public CraftingExecutionRequest(CraftingRecipeSnapshot snapshot, CraftingPlan plan,
            Map<WorkstationType, Station> stations, PlayerInventoryAccount account) {
        this(snapshot, plan, stations, account, Integer.MAX_VALUE);
    }

    public record Station(String dimension, BlockPosition position, BlockPosition standing) {
        public Station {
            Objects.requireNonNull(dimension);
            Objects.requireNonNull(position);
        }

        public Station(String dimension, BlockPosition position) {
            this(dimension, position, null);
        }
    }
}
