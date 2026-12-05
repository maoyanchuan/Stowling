package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.TaskStep;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

final class SelectStorageTargetModule implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final String itemSource;
    private final boolean allowCacheFallback;
    private TaskModuleExecutor preparation;
    private ContainerTarget preparedTarget;

    SelectStorageTargetModule(TaskExecutionContext context, TaskStep step) {
        this.context = context;
        String configured = ResourceReferenceSupport.optionalParameter(
                step,
                TaskModuleIds.ITEM_SOURCE
        );
        this.itemSource = configured == null || configured.isBlank()
                ? "carried"
                : configured;
        this.allowCacheFallback = TaskModuleSupport.booleanParameter(
                step,
                TaskModuleIds.ALLOW_CACHE_FALLBACK,
                false
        );
    }

    @Override
    public TaskModuleResult start() {
        Map<String, Integer> items = context.workspace().itemsForSource(itemSource);
        ContainerTarget target = context.workspace().selectStorageTarget(
                itemSource, allowCacheFallback, context.storageAutomation().storageOrder(items))
                .orElse(null);
        if (target == null) {
            String reason = context.workspace().storageFailureReason();
            return TaskModuleResult.failed("没有可用的分类目的容器"
                    + (reason.isEmpty() ? "" : "；最后一次失败：" + reason));
        }
        if (context.workspace().selectedStorageUsesCacheFallback()) {
            String reason = context.workspace().storageFailureReason();
            context.workspace().recordAnomaly(target.position(), "退回缓存",
                    "分类目的容器不可用，物品将存回缓存"
                            + (reason.isEmpty() ? "" : "；原因：" + reason));
            return TaskModuleResult.succeeded("分类目的容器不可用，物品将存回缓存 "
                    + target.position());
        }
        if (context.workspace().isClassificationStorage(target)) {
            Set<String> accepted = context.workspace().acceptedItemsByContainer()
                    .getOrDefault(target, Set.of());
            Map<String, Integer> incoming = new LinkedHashMap<>();
            items.forEach((key, count) -> {
                if (context.workspace().matchesClassificationItem(key, accepted)) {
                    incoming.put(key, count);
                }
            });
            preparedTarget = target;
            preparation = context.storageAutomation().prepareDeposit(context, target, incoming)
                    .orElse(null);
        }
        return preparation == null
                ? TaskModuleResult.succeeded("已选择分类目的容器 " + target.position())
                : handlePreparation(preparation.start());
    }

    @Override
    public TaskModuleResult tick() {
        if (preparation == null) {
            throw new IllegalStateException("storage selection already completed");
        }
        return handlePreparation(preparation.tick());
    }

    private TaskModuleResult handlePreparation(TaskModuleResult result) {
        if (result.state() == TaskModuleState.FAILED
                && context.workspace().classificationTask()
                && preparedTarget != null
                && result.unconfirmed().isEmpty() && preparation.safeToStop()
                && !context.storageAutomation().hasTemporaryResources(
                        context.workspace().inventoryAccount().ownerId())) {
            context.workspace().recordAnomaly(preparedTarget.position(), "存前准备",
                    result.message());
            context.workspace().markTargetUnavailable(preparedTarget, result.message());
            return TaskModuleResult.succeeded(result.message() + "；已跳过该分类箱");
        }
        return result;
    }

    @Override
    public void cancel() {
        if (preparation != null) {
            preparation.cancel();
        }
    }

    @Override
    public void requestStop() {
        if (preparation != null) {
            preparation.requestStop();
        }
    }

    @Override
    public boolean safeToStop() {
        return preparation == null || preparation.safeToStop();
    }
}
