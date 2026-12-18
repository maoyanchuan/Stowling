package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.category.CategoryRuleResult;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import net.minecraft.client.Minecraft;

/** Resolve the permitted storage groups and sample chests once, independently of the cargo source. */
final class WarehouseZoneSurvey implements TaskModuleExecutor {
    private final Minecraft client;
    private final TaskExecutionContext context;
    private final MinecraftContainerModule containers;
    private final WorldScanModule scanner;
    private final String dimension;
    private final ArrayDeque<ResourceReference> remainingZones;
    private final Map<UUID, CategoryRuleResult> zones = new LinkedHashMap<>();
    private ClassificationZoneSurvey survey;
    private final ArrayDeque<ContainerTarget> samples = new ArrayDeque<>();
    private WarehouseVisit visit;
    private MinecraftContainerModule.StorageRequest sampleRead;
    private TaskModuleResult terminal;
    private boolean stopping;

    WarehouseZoneSurvey(Minecraft client, TaskExecutionContext context, MinecraftContainerModule containers,
            WorldScanModule scanner, String dimension, Collection<ResourceReference> locations) {
        this.client = client;
        this.context = context;
        this.containers = containers;
        this.scanner = scanner;
        this.dimension = dimension;
        remainingZones = new ArrayDeque<>(locations);
    }

    WarehouseCatalog catalog() {
        if (!remainingZones.isEmpty()) throw new IllegalStateException("尚未完成分类区识别");
        return new WarehouseCatalog(zones, id -> {
            var options = context.categoryZones().get(id).categoryOptions();
            return options == null || options.unstackableOverflowRef().isEmpty()
                    ? null : ResourceReference.parse(options.unstackableOverflowRef());
        });
    }

    public TaskModuleResult start() { return tick(); }

    public void requestStop() {
        stopping = true;
        if (visit != null) visit.requestStop();
    }

    public boolean safeToStop() { return visit == null || visit.safeToStop(); }
    public void cancel() {
        stopping = true;
        if (visit != null) visit.cancel();
    }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (stopping) return visit == null ? TaskModuleResult.succeeded("已停止核对") : visit.tick();
        if (remainingZones.isEmpty()) return terminal = TaskModuleResult.succeeded("已核对储存区域");
        var ref = remainingZones.element();
        if (survey == null) {
            var zone = context.categoryZones().get(ref.uuid());
            if (zone == null) return terminal = TaskModuleResult.failed("引用的分类区不存在");
            survey = new ClassificationZoneSurvey(scanner::scan, zone, dimension, client.level.getMinY(), client.level.getMaxY());
            samples.addAll(survey.samples());
        }
        if (!samples.isEmpty()) {
            var target = samples.element();
            if (visit == null) {
                visit = new WarehouseVisit(context.navigation(), target, () -> {
                    sampleRead = containers.interact(context, target, new ContainerInteraction(
                            ContainerInteraction.Operation.OPEN, ResourceReference.output("marker"), "", 0));
                    return sampleRead;
                });
            }
            var result = visit.tick();
            if (ClassificationTransfers.pending(result)) return result;
            if (result.state() != TaskModuleState.SUCCEEDED) return terminal = result;
            if (!sampleRead.hasFinalObservation()) return terminal = TaskModuleResult.failed("未取得样品箱表层明细");
            survey.recordSample(target, sampleRead.contents().stream().filter(stack -> !stack.isEmpty())
                    .map(MinecraftItemIdentity::base).distinct().toList());
            visit = null;
            sampleRead = null;
            samples.remove();
            return TaskModuleResult.running("已读取样品箱 " + target.position());
        }
        zones.put(ref.uuid(), survey.resolve());
        remainingZones.remove();
        survey = null;
        return TaskModuleResult.running("已识别分类区");
    }
}
