package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ClassificationLayoutEntry;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import dev.stowling.v2.model.TaskStep;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class ResolveContainerCategoriesModule implements TaskModuleExecutor {
    private final TaskExecutionContext context;
    private final CategoryZoneDefinition zone;
    private final Set<String> containerTypes;
    private final int maxVolume;
    private final boolean allowEmptyContainerScan;
    private final Set<CategoryMarkerSource> markerSources;

    ResolveContainerCategoriesModule(
            TaskExecutionContext context,
            TaskStep step
    ) {
        this.context = context;
        ResourceReference reference = ResourceReferenceSupport.reference(
                step,
                TaskModuleIds.CATEGORY_ZONE_REF,
                ResourceType.CATEGORY_ZONE,
                TaskModuleIds.CATEGORY_ZONE_ID
        );
        CategoryZoneDefinition configuredZone =
                ResourceReferenceSupport.categoryZone(context, reference);
        this.zone = dev.stowling.v2.model.UnstackableZoneRouting.forExecution(
                TaskModuleSupport.categoryZoneSelection(step, configuredZone),
                context.workspace().classificationTask());
        this.containerTypes = TaskModuleSupport.containerTypes(step);
        this.maxVolume = TaskModuleSupport.integerParameter(
                step,
                TaskModuleIds.MAX_VOLUME,
                TaskModuleSupport.DEFAULT_SCAN_VOLUME
        );
        this.allowEmptyContainerScan = TaskModuleSupport.booleanParameter(
                step,
                TaskModuleIds.ALLOW_EMPTY_CONTAINER_SCAN,
                false
        );
        this.markerSources = TaskModuleSupport.optionalMarkerSources(step);
    }

    @Override
    public TaskModuleResult start() {
        ContainerScanResult cacheScan = context.workspace().containerScan()
                .orElse(null);
        if (cacheScan == null && !allowEmptyContainerScan) {
            return TaskModuleResult.failed("缺少有效的缓存容器扫描结果");
        }
        if (cacheScan != null && !cacheScan.succeeded()) {
            return TaskModuleResult.failed(cacheScan.message());
        }
        Map<BlockPosition, Set<String>> markerContents = new LinkedHashMap<>();
        if (requiresContainerContents()) {
            for (var segment : dev.stowling.v2.model.CategoryStandingSubregions.segments(
                    zone, context.workspace().classificationTask())) {
                var binding = segment.binding();
                if (UnstackableCategoryRule.ID.equals(binding.ruleId())) {
                    continue;
                }
                if (markerSources == null && !ContainerContentsCategoryRule.ID.equals(
                        binding.ruleId())) {
                    continue;
                }
                Map<BlockPosition, Set<String>> cached = context
                        .categoryMarkerCache()
                        .contents(binding.id())
                        .orElse(null);
                if (cached == null) {
                    return TaskModuleResult.failed(
                            "缺少分类容器缓存，请先执行分类标记流程"
                    );
                }
                markerContents.putAll(cached);
            }
        }
        CategoryZoneResult result = context.categoryZonesPort().resolve(zone, containerTypes,
                maxVolume, markerContents, markerSources,
                context.workspace().classificationTask());
        if (!result.succeeded()) {
            return TaskModuleResult.failed(result.message());
        }
        if (result.categories().keySet().stream()
                .anyMatch(UnstackableCategoryRule::isLayoutCategory)) {
            result = expandUnstackableCategories(result, cacheScan);
        }
        if (context.workspace().classificationTask()) {
            Map<String, List<ContainerTarget>> scoped = new LinkedHashMap<>();
            result.categories().forEach((key, values) -> scoped.put(key, values.stream()
                    .map(ContainerTarget::forClassificationStanding).toList()));
            var layout = result.layout().stream();
            if (context.workspace().protectOnlyNamedLooseItems()) {
                scoped.keySet().removeIf(ItemIdentity::isNamedLooseSelector);
                layout = layout.filter(entry -> !ItemIdentity.isNamedLooseSelector(entry.itemId()));
            }
            result = CategoryZoneResult.success(scoped, layout.map(entry ->
                    new ClassificationLayoutEntry(entry.itemId(), entry.containers().stream()
                            .map(ContainerTarget::forClassificationStanding).toList())).toList());
        }
        Map<ContainerTarget, Set<String>> accepted = new LinkedHashMap<>();
        List<ContainerTarget> targets = new ArrayList<>();
        for (Map.Entry<String, List<ContainerTarget>> entry
                : result.categories().entrySet()) {
            for (ContainerTarget target : entry.getValue()) {
                accepted.computeIfAbsent(
                        target,
                        ignored -> new LinkedHashSet<>()
                ).add(entry.getKey());
                if (!targets.contains(target)) {
                    targets.add(target);
                }
            }
        }
        Set<String> categories = result.categories().keySet();
        List<ContainerTarget> demandSources = new ArrayList<>();
        if (cacheScan != null) demandSources.addAll(cacheScan.containers());
        demandSources.addAll(context.storageAutomation().recoveryContainers(context));
        Set<String> demand = context.workspace().classificationDemand(demandSources, categories);
        context.workspace().setClassificationDemand(demand);

        List<ContainerTarget> cacheTargets = new ArrayList<>();
        if (cacheScan != null) {
            cacheScan.containers().stream()
                    .filter(target -> context.workspace()
                            .hasRecordedClassifiableStock(target, categories))
                    .forEach(cacheTargets::add);
        }
        for (ContainerTarget temporary : demandSources) {
            if (!context.workspace().hasRecordedClassifiableStock(temporary, categories)) continue;
            if (cacheTargets.stream().noneMatch(value ->
                    value.position().equals(temporary.position()))
                    && targets.stream().noneMatch(value ->
                            value.position().equals(temporary.position()))) {
                cacheTargets.add(temporary);
            }
        }
        List<ContainerTarget> partialTargets = context.workspace().classificationTask()
                ? targets.stream().filter(target -> accepted.getOrDefault(target, Set.of())
                        .stream().anyMatch(demand::contains)).toList() : targets;
        List<ContainerTarget> partialBoxes = partialTargets.isEmpty() ? List.of()
                : context.storageAutomation().partialBoxSources(context, partialTargets);
        Set<BlockPosition> partialBoxPositions = new LinkedHashSet<>();
        partialBoxes.forEach(target -> partialBoxPositions.addAll(target.entrances()));
        context.workspace().setResolvedCategories(
                targets,
                accepted,
                dev.stowling.automation.PartialBoxSourcePlan.combine(cacheTargets,
                        partialBoxes, targets),
                result.layout(),
                partialBoxPositions
        );
        return TaskModuleResult.succeeded(
                "已解析 " + accepted.size() + " 个分类目标容器"
        );
    }

    private CategoryZoneResult expandUnstackableCategories(CategoryZoneResult result,
            ContainerScanResult cacheScan) {
        Set<String> unstackableKeys = new LinkedHashSet<>();
        Set<BlockPosition> cachePositions = new LinkedHashSet<>();
        if (cacheScan != null) {
            for (ContainerTarget cache : cacheScan.containers()) {
                cachePositions.addAll(cache.entrances());
                unstackableKeys.addAll(context.storageAutomation()
                        .unstackableItems(context, cache));
            }
        }
        if (context.workspace().classificationTask()) {
            unstackableKeys.addAll(context.storageAutomation().carriedUnstackableItems(context));
        }
        Map<String, List<ContainerTarget>> categories = new LinkedHashMap<>();
        List<ClassificationLayoutEntry> layout = new ArrayList<>();
        Set<String> labeled = new LinkedHashSet<>();
        for (ClassificationLayoutEntry entry : result.layout()) {
            if (entry.containers().stream().anyMatch(target -> target.entrances().stream()
                    .noneMatch(cachePositions::contains))) {
                labeled.add(entry.itemId());
            }
        }
        for (ClassificationLayoutEntry entry : result.layout()) {
            if (!UnstackableCategoryRule.isLayoutCategory(entry.itemId())) {
                categories.computeIfAbsent(entry.itemId(), ignored -> new ArrayList<>())
                        .addAll(entry.containers());
                layout.add(entry);
                continue;
            }
            List<ContainerTarget> targets = entry.containers().stream()
                    .filter(target -> target.entrances().stream().noneMatch(cachePositions::contains))
                    .toList();
            if (targets.isEmpty()) {
                continue;
            }
            for (String key : unstackableKeys) {
                String family = UnstackableCategoryRule.familyCategory(key);
                String destination = labeled.contains(family)
                        ? family : UnstackableCategoryRule.CATEGORY;
                if (!destination.equals(entry.itemId())) {
                    continue;
                }
                String selector = ItemIdentity.exact(key);
                categories.computeIfAbsent(selector, ignored -> new ArrayList<>()).addAll(targets);
                layout.add(new ClassificationLayoutEntry(selector, targets));
            }
        }
        return CategoryZoneResult.success(categories, layout);
    }

    @Override
    public TaskModuleResult tick() {
        throw new IllegalStateException("category resolve already completed");
    }

    @Override
    public void cancel() {
    }

    private boolean requiresContainerContents() {
        if (markerSources != null) {
            return markerSources.contains(
                    CategoryMarkerSource.CONTAINER_CONTENTS
            );
        }
        return zone.bindings().stream().anyMatch(binding ->
                ContainerContentsCategoryRule.ID.equals(binding.ruleId())
        );
    }
}
