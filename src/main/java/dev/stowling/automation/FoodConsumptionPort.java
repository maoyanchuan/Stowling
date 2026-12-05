package dev.stowling.automation;

import java.util.Set;

public interface FoodConsumptionPort {
    FoodStatus observe();

    FoodConsumptionResult startEating(String itemId);

    default FoodConsumptionResult startEating(String itemId, Set<String> allowedKeys) {
        return FoodConsumptionResult.failed("无法确认食物来源");
    }

    FoodConsumptionResult pollEating();

    void cancelEating();

    default FoodConsumptionResult startAcquiringFood(
            ContainerTarget target,
            String itemId
    ) {
        return FoodConsumptionResult.failed("食物获取组件不可用");
    }

    default FoodConsumptionResult startAcquiringFood(
            ContainerTarget target, String itemId, boolean replenish
    ) {
        return replenish ? FoodConsumptionResult.failed("食物补给组件不可用")
                : startAcquiringFood(target, itemId);
    }

    default FoodConsumptionResult pollAcquiringFood() {
        return FoodConsumptionResult.failed("食物获取组件不可用");
    }

    default FoodConsumptionResult startAcquiringFood(
            ContainerTarget target, String itemId, boolean replenish, int count
    ) {
        return FoodConsumptionResult.failed("食物补给组件不支持指定拿取数量");
    }

    /** Stop a trip before opening the food container. */
    default void stopApproachingFood() {}

    /** Finish the issued transfer and return its receipt without starting another batch. */
    default void stopAcquiringAfterBatch() {
        throw new UnsupportedOperationException("食物补给组件不支持按批次停止");
    }

    default void cancelAcquiringFood() {
    }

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

        @Override
        public FoodConsumptionResult startAcquiringFood(
                ContainerTarget target,
                String itemId
        ) {
            return FoodConsumptionResult.failed("食物获取组件不可用");
        }

        @Override
        public FoodConsumptionResult pollAcquiringFood() {
            return FoodConsumptionResult.failed("食物获取组件不可用");
        }
    };
}
