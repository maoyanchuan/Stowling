package dev.stowling.automation;

import java.util.Set;

public interface FoodConsumptionPort {
    FoodStatus observe();

    /** Require a known food before requesting ordinary warehouse stock by item ID. */
    default boolean isFood(String itemId) {
        return false;
    }

    default int maxStackSize(String itemId) {
        return 64;
    }

    FoodConsumptionResult startEating(String itemId);

    default FoodConsumptionResult startEating(String itemId, Set<String> allowedKeys) {
        return FoodConsumptionResult.failed("无法确认食物来源");
    }

    FoodConsumptionResult pollEating();

    void cancelEating();

    FoodConsumptionPort UNAVAILABLE = new FoodConsumptionPort() {
        @Override
        public FoodStatus observe() {
            return FoodStatus.disconnected();
        }

        @Override
        public FoodConsumptionResult startEating(String itemId) {
            return FoodConsumptionResult.failed("自动进食组件不可用");
        }

        @Override
        public FoodConsumptionResult pollEating() {
            return FoodConsumptionResult.failed("自动进食组件不可用");
        }

        @Override
        public void cancelEating() {
        }

    };
}
