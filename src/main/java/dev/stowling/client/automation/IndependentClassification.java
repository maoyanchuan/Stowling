package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.ClassificationRouting;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.util.function.Function;
import net.minecraft.client.Minecraft;

/** Declares the player's classification order and forwards lifecycle signals. */
final class IndependentClassification implements TaskModuleExecutor.Yieldable {
    private final WarehouseDelivery delivery;

    IndependentClassification(Minecraft client, TaskExecutionContext context, TaskStep step, ClassificationRouting routing,
            MinecraftWarehouseManagement warehouses, MinecraftContainerModule containers,
            ShulkerOperationsPort boxes, Function<ContainerTarget, ShulkerOperationsPort.PlacementConstraints> placement) {
        var settings = step.parameters();
        var destination = context.workspace().cleanupPolicy().destinationRef();
        var request = new WarehouseDelivery.Request(
                ResourceReference.parse(settings.get(ConfigValidator.CACHE_LOCATION_REF)),
                ContainerCacheRefresh.readTargets(settings), routing,
                Boolean.parseBoolean(settings.get("sourceBoxPreprocessingEnabled")),
                destination == null ? null : ResourceReference.parse(destination));
        delivery = warehouses.delivery(client, context, request, containers, boxes, placement);
    }

    @Override public TaskModuleResult start() { return delivery.start(); }
    @Override public TaskModuleResult tick() { return delivery.tick(); }
    @Override public void requestYield(boolean immediate) { delivery.requestYield(); }
    @Override public boolean yielded() { return delivery.yielded(); }
    @Override public void resumeAfterFood() { delivery.resume(WarehouseDelivery.Resume.EXCLUSIVE_PAUSE); }
    @Override public void resumeTurn() { delivery.resume(WarehouseDelivery.Resume.SHARED_TURN); }
    @Override public void requestStop() { delivery.requestStop(); }
    @Override public boolean safeToStop() { return delivery.safeToStop(); }
    @Override public void cancel() { delivery.cancel(); }
}
