package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.TaskStep;
import java.util.Map;

final class SelectStorageTargetModule implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final String itemSource;
    private final boolean allowCacheFallback;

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
        return TaskModuleResult.succeeded("已选择分类目的容器 " + target.position());
    }

    @Override
    public TaskModuleResult tick() {
        throw new IllegalStateException("仓库选箱已结束");
    }

    @Override
    public void cancel() {
        // Selection completes synchronously.
    }
}
