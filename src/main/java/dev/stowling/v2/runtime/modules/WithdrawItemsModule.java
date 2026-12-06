package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.TaskStep;
import java.util.LinkedHashSet;
import java.util.Set;

final class WithdrawItemsModule {
    private static final String CLASSIFIED = "classified";

    static TaskModuleExecutor create(TaskExecutionContext context, TaskStep step) {
        ContainerTarget target = target(context, step);
        boolean classificationBatch = context.workspace().cacheContainers().contains(target)
                && !context.workspace().acceptedItemsByContainer().isEmpty();
        boolean standalone = context.workspace().classificationTask();
        return context.storageAutomation().withdrawItems(context, new StorageAutomationPort.WithdrawalRequest(
                target, matchingItems(context, step, target), classificationBatch,
                classificationBatch ? fullBoxCategories(context) : Set.of(), standalone, standalone), result -> {
                    if (result.hasCargo()) context.workspace().resetStorageSelection();
                    context.workspace().setCacheHasMore(result.cacheHasMore());
                });
    }

    private static Set<String> fullBoxCategories(TaskExecutionContext context) {
        Set<String> categories = new LinkedHashSet<>();
        Set<String> flexible = new LinkedHashSet<>();
        context.workspace().acceptedItemsByContainer().forEach((container, accepted) -> {
            Set<String> destination = container.storagePolicy().mode() == StorageMode.BOX_ONLY
                    && !container.storagePolicy().allowPartialBoxes()
                    ? categories : flexible;
            accepted.stream().map(ItemIdentity::category).forEach(destination::add);
        });
        categories.removeAll(flexible);
        return Set.copyOf(categories);
    }

    private static Set<String> matchingItems(
            TaskExecutionContext context,
            TaskStep step,
            ContainerTarget target
    ) {
        String source = ResourceReferenceSupport.optionalParameter(
                step,
                TaskModuleIds.ITEM_SOURCE
        );
        if (source == null || source.isBlank() || CLASSIFIED.equals(source)) {
            return context.workspace().remainingCacheCategories(target);
        }
        throw new IllegalArgumentException(
                "WITHDRAW_ITEMS supports itemSource=classified"
        );
    }

    private static ContainerTarget target(
            TaskExecutionContext context,
            TaskStep step
    ) {
        ResourceReference reference = ResourceReferenceSupport.reference(
                step,
                TaskModuleIds.TARGET_REF,
                ResourceType.OUTPUT
        );
        if (reference.type() == ResourceType.OUTPUT) {
            return ResourceReferenceSupport.output(
                    context.workspace(),
                    reference
            );
        }
        if (reference.type() == ResourceType.COORDINATE) {
            return ResourceReferenceSupport.coordinateContainer(context, reference, "container");
        }
        throw new IllegalArgumentException(
                "WITHDRAW_ITEMS target must be a container output"
        );
    }
}

