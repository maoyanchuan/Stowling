package dev.stowling.v2.model;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

public record AutoClassifyDefinition(
        UUID id,
        String name,
        boolean enabled,
        boolean collectionEnabled,
        boolean classificationEnabled,
        String detectionCoordinateRef,
        Integer pickupRadius,
        String cacheLocationRef,
        List<AutoClassifyAreaDefinition> classificationAreas,
        TaskPriority collectionPriority,
        boolean overflowEnabled,
        TaskCleanupPolicy cleanupPolicy,
        String unstackableRegionRef, // Read legacy settings before converting them to layout refs.
        String overflowDestinationRef,
        CacheIntakePolicy cachePolicy,
        Kind kind,
        String followUpTaskRef,
        Integer detectionIntervalSeconds,
        Integer followUpDelaySeconds,
        Boolean followUpEnabled,
        ClassificationRemainderPolicy remainderPolicy,
        Boolean robotWarehouseMixedBoxes,
        boolean packingRecoveryStandBeforePlaceEnabled,
        boolean sourceBoxPreprocessingEnabled
) {

    public AutoClassifyDefinition(
            UUID id,
            String name,
            boolean enabled,
            boolean collectionEnabled,
            boolean classificationEnabled,
            String detectionCoordinateRef,
            Integer pickupRadius,
            String cacheLocationRef,
            List<AutoClassifyAreaDefinition> classificationAreas,
            TaskPriority collectionPriority,
            boolean overflowEnabled,
            TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef,
            String overflowDestinationRef,
            CacheIntakePolicy cachePolicy,
            Kind kind,
            String followUpTaskRef,
            Integer detectionIntervalSeconds,
            Integer followUpDelaySeconds,
            Boolean followUpEnabled,
            ClassificationRemainderPolicy remainderPolicy,
            Boolean robotWarehouseMixedBoxes,
            boolean packingRecoveryStandBeforePlaceEnabled
    ) {
        this(id, name, enabled, collectionEnabled, classificationEnabled, detectionCoordinateRef,
                pickupRadius, cacheLocationRef, classificationAreas, collectionPriority, overflowEnabled,
                cleanupPolicy, unstackableRegionRef, overflowDestinationRef, cachePolicy, kind,
                followUpTaskRef, detectionIntervalSeconds, followUpDelaySeconds, followUpEnabled,
                remainderPolicy, robotWarehouseMixedBoxes, packingRecoveryStandBeforePlaceEnabled, false);
    }


    public AutoClassifyDefinition(UUID id, String name, boolean enabled,
            boolean collectionEnabled, boolean classificationEnabled, String detectionCoordinateRef,
            Integer pickupRadius, String cacheLocationRef, List<AutoClassifyAreaDefinition> areas,
            TaskPriority priority, boolean overflowEnabled, TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef, String overflowDestinationRef, CacheIntakePolicy cachePolicy,
            Kind kind, String followUpTaskRef, Integer detectionIntervalSeconds,
            Integer followUpDelaySeconds, Boolean followUpEnabled,
            ClassificationRemainderPolicy remainderPolicy, Boolean robotWarehouseMixedBoxes) {
        this(id, name, enabled, collectionEnabled, classificationEnabled, detectionCoordinateRef,
                pickupRadius, cacheLocationRef, areas, priority, overflowEnabled, cleanupPolicy,
                unstackableRegionRef, overflowDestinationRef, cachePolicy, kind, followUpTaskRef,
                detectionIntervalSeconds, followUpDelaySeconds, followUpEnabled, remainderPolicy,
                robotWarehouseMixedBoxes, false);
    }

    public AutoClassifyDefinition(
            UUID id,
            String name,
            boolean enabled,
            boolean collectionEnabled,
            boolean classificationEnabled,
            String detectionCoordinateRef,
            Integer pickupRadius,
            String cacheLocationRef,
            List<AutoClassifyAreaDefinition> classificationAreas,
            TaskPriority collectionPriority,
            boolean overflowEnabled,
            TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef,
            String overflowDestinationRef,
            CacheIntakePolicy cachePolicy,
            Kind kind,
            String followUpTaskRef,
            Integer detectionIntervalSeconds,
            Integer followUpDelaySeconds,
            Boolean followUpEnabled,
            ClassificationRemainderPolicy remainderPolicy
    ) {
        this(id, name, enabled, collectionEnabled, classificationEnabled,
                detectionCoordinateRef, pickupRadius, cacheLocationRef, classificationAreas,
                collectionPriority, overflowEnabled, cleanupPolicy, unstackableRegionRef,
                overflowDestinationRef, cachePolicy, kind, followUpTaskRef,
                detectionIntervalSeconds, followUpDelaySeconds, followUpEnabled,
                remainderPolicy, null);
    }

    public AutoClassifyDefinition(
            UUID id,
            String name,
            boolean enabled,
            boolean collectionEnabled,
            boolean classificationEnabled,
            String detectionCoordinateRef,
            Integer pickupRadius,
            String cacheLocationRef,
            List<AutoClassifyAreaDefinition> classificationAreas,
            TaskPriority collectionPriority,
            boolean overflowEnabled,
            TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef,
            String overflowDestinationRef,
            CacheIntakePolicy cachePolicy,
            Kind kind,
            String followUpTaskRef,
            Integer detectionIntervalSeconds,
            Integer followUpDelaySeconds,
            Boolean followUpEnabled
    ) {
        this(id, name, enabled, collectionEnabled, classificationEnabled,
                detectionCoordinateRef, pickupRadius, cacheLocationRef, classificationAreas,
                collectionPriority, overflowEnabled, cleanupPolicy, unstackableRegionRef,
                overflowDestinationRef, cachePolicy, kind, followUpTaskRef,
                detectionIntervalSeconds, followUpDelaySeconds, followUpEnabled, null);
    }

    public enum Kind {
        COMBINED,
        PICKUP,
        CLASSIFICATION
    }

    public AutoClassifyDefinition(UUID id, String name, boolean enabled,
            boolean collectionEnabled, boolean classificationEnabled, String detectionCoordinateRef,
            Integer pickupRadius, String cacheLocationRef, List<AutoClassifyAreaDefinition> areas,
            TaskPriority priority, boolean overflowEnabled, TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef, String overflowDestinationRef, CacheIntakePolicy cachePolicy,
            Kind kind, String followUpTaskRef, Integer detectionIntervalSeconds,
            Integer followUpDelaySeconds) {
        this(id, name, enabled, collectionEnabled, classificationEnabled, detectionCoordinateRef,
                pickupRadius, cacheLocationRef, areas, priority, overflowEnabled, cleanupPolicy,
                unstackableRegionRef, overflowDestinationRef, cachePolicy, kind, followUpTaskRef,
                detectionIntervalSeconds, followUpDelaySeconds, null);
    }

    public AutoClassifyDefinition(UUID id, String name, boolean enabled,
            boolean collectionEnabled, boolean classificationEnabled, String detectionCoordinateRef,
            Integer pickupRadius, String cacheLocationRef, List<AutoClassifyAreaDefinition> areas,
            TaskPriority priority, boolean overflowEnabled, TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef, String overflowDestinationRef, CacheIntakePolicy cachePolicy,
            Kind kind, String followUpTaskRef) {
        this(id, name, enabled, collectionEnabled, classificationEnabled, detectionCoordinateRef,
                pickupRadius, cacheLocationRef, areas, priority, overflowEnabled, cleanupPolicy,
                unstackableRegionRef, overflowDestinationRef, cachePolicy, kind, followUpTaskRef,
                null, null);
    }

    public AutoClassifyDefinition(UUID id, String name, boolean enabled,
            boolean collectionEnabled, boolean classificationEnabled, String detectionCoordinateRef,
            Integer pickupRadius, String cacheLocationRef, List<AutoClassifyAreaDefinition> areas,
            TaskPriority priority, boolean overflowEnabled, TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef, String overflowDestinationRef,
            CacheIntakePolicy cachePolicy) {
        this(id, name, enabled, collectionEnabled, classificationEnabled, detectionCoordinateRef,
                pickupRadius, cacheLocationRef, areas, priority, overflowEnabled, cleanupPolicy,
                unstackableRegionRef, overflowDestinationRef, cachePolicy, Kind.COMBINED, null);
    }

    public AutoClassifyDefinition(UUID id, String name, boolean enabled,
            boolean collectionEnabled, boolean classificationEnabled, String detectionCoordinateRef,
            Integer pickupRadius, String cacheLocationRef, List<AutoClassifyAreaDefinition> areas,
            TaskPriority priority, boolean overflowEnabled, TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef, String overflowDestinationRef) {
        this(id, name, enabled, collectionEnabled, classificationEnabled, detectionCoordinateRef,
                pickupRadius, cacheLocationRef, areas, priority, overflowEnabled, cleanupPolicy,
                unstackableRegionRef, overflowDestinationRef, null);
    }

    public AutoClassifyDefinition(UUID id, String name, boolean enabled,
            boolean collectionEnabled, boolean classificationEnabled, String detectionCoordinateRef,
            Integer pickupRadius, String cacheLocationRef, List<AutoClassifyAreaDefinition> areas,
            TaskPriority priority, boolean overflowEnabled, TaskCleanupPolicy cleanupPolicy,
            String unstackableRegionRef) {
        this(id, name, enabled, collectionEnabled, classificationEnabled, detectionCoordinateRef,
                pickupRadius, cacheLocationRef, areas, priority, overflowEnabled, cleanupPolicy,
                unstackableRegionRef, null);
    }

    public AutoClassifyDefinition(
            UUID id,
            String name,
            boolean enabled,
            boolean collectionEnabled,
            boolean classificationEnabled,
            String detectionCoordinateRef,
            Integer pickupRadius,
            String cacheLocationRef,
            List<AutoClassifyAreaDefinition> classificationAreas,
            TaskPriority collectionPriority,
            boolean overflowEnabled,
            TaskCleanupPolicy cleanupPolicy
    ) {
        this(id, name, enabled, collectionEnabled, classificationEnabled,
                detectionCoordinateRef, pickupRadius, cacheLocationRef, classificationAreas,
                collectionPriority, overflowEnabled, cleanupPolicy, null);
    }

    public AutoClassifyDefinition(
            UUID id,
            String name,
            boolean enabled,
            boolean collectionEnabled,
            boolean classificationEnabled,
            String detectionCoordinateRef,
            Integer pickupRadius,
            String cacheLocationRef,
            List<AutoClassifyAreaDefinition> classificationAreas,
            TaskPriority collectionPriority,
            boolean overflowEnabled
    ) {
        this(id, name, enabled, collectionEnabled, classificationEnabled,
                detectionCoordinateRef, pickupRadius, cacheLocationRef, classificationAreas,
                collectionPriority, overflowEnabled, null);
    }

    public AutoClassifyDefinition(
            UUID id,
            String name,
            boolean enabled,
            boolean collectionEnabled,
            boolean classificationEnabled,
            String detectionCoordinateRef,
            Integer pickupRadius,
            String cacheLocationRef,
            List<AutoClassifyAreaDefinition> classificationAreas,
            TaskPriority collectionPriority
    ) {
        this(id, name, enabled, collectionEnabled, classificationEnabled,
                detectionCoordinateRef, pickupRadius, cacheLocationRef, classificationAreas,
                collectionPriority, false);
    }

    public static final int DEFAULT_PICKUP_RADIUS = 4;
    public static final int MIN_PICKUP_RADIUS = 1;
    public static final int MAX_PICKUP_RADIUS = 64;
    public static final int DEFAULT_DETECTION_INTERVAL_SECONDS = 5;
    public static final int MAX_DETECTION_INTERVAL_SECONDS = 60;
    public static final int DEFAULT_FOLLOW_UP_DELAY_SECONDS = 30;
    public static final int MAX_FOLLOW_UP_DELAY_SECONDS = 86_400;

    public static boolean isPickupTask(TaskDefinition task) {
        return task != null && task.steps().size() == 1
                && task.steps().getFirst().kind() == TaskStepKind.ACTION
                && dev.stowling.v2.config.ConfigValidator.DROPPED_ITEM_PICKUP
                        .equals(task.steps().getFirst().moduleId())
                && task.steps().getFirst().steps().isEmpty()
                && task.steps().getFirst().otherwise().isEmpty();
    }

    public AutoClassifyDefinition {
        detectionIntervalSeconds = detectionIntervalSeconds == null
                ? DEFAULT_DETECTION_INTERVAL_SECONDS : detectionIntervalSeconds;
        followUpDelaySeconds = followUpDelaySeconds == null
                ? DEFAULT_FOLLOW_UP_DELAY_SECONDS : followUpDelaySeconds;
        if (detectionIntervalSeconds < 1
                || detectionIntervalSeconds > MAX_DETECTION_INTERVAL_SECONDS) {
            throw new IllegalArgumentException("掉落物检测间隔需为 1 至 60 秒");
        }
        if (followUpDelaySeconds < 0 || followUpDelaySeconds > MAX_FOLLOW_UP_DELAY_SECONDS) {
            throw new IllegalArgumentException("创建任务倒计时需为 0 至 86400 秒");
        }
        robotWarehouseMixedBoxes = robotWarehouseMixedBoxes == null
                || robotWarehouseMixedBoxes;
        kind = kind == null ? Kind.COMBINED : kind;
        sourceBoxPreprocessingEnabled = kind == Kind.CLASSIFICATION && sourceBoxPreprocessingEnabled;
        packingRecoveryStandBeforePlaceEnabled = kind == Kind.CLASSIFICATION && packingRecoveryStandBeforePlaceEnabled;
        remainderPolicy = remainderPolicy == null
                ? ClassificationRemainderPolicy.DEFAULT : remainderPolicy;
        if (kind != Kind.COMBINED) {
            collectionEnabled = kind == Kind.PICKUP;
            classificationEnabled = kind == Kind.CLASSIFICATION;
            unstackableRegionRef = null;
        }
        if (kind == Kind.PICKUP) {
            classificationAreas = List.of();
            overflowEnabled = false;
        }
        if (kind != Kind.COMBINED) {
            if (followUpTaskRef != null && !followUpTaskRef.isBlank()) {
                followUpTaskRef = requireReference(followUpTaskRef, ResourceType.TASK,
                        "followUpTaskRef");
                if (ResourceReference.parse(followUpTaskRef).uuid().equals(id)) {
                    throw new IllegalArgumentException(kind == Kind.PICKUP
                            ? "掉落物拾取结束后不能创建自身" : "分类结束后不能创建自身");
                }
            } else {
                followUpTaskRef = null;
            }
        } else {
            followUpTaskRef = null;
        }
        // Legacy configurations used the task reference itself as the opt-in.
        followUpEnabled = kind != Kind.COMBINED && (followUpEnabled == null
                ? kind == Kind.PICKUP && followUpTaskRef != null : followUpEnabled);
        if (kind == Kind.CLASSIFICATION) {
            if (remainderPolicy.overflowDestinationRefs() != null) {
                remainderPolicy = new ClassificationRemainderPolicy(
                        remainderPolicy.overflowDestinationRefs(),
                        remainderPolicy.unclassifiableDestinationRef());
            } else {
                remainderPolicy = new ClassificationRemainderPolicy(false, null,
                        remainderPolicy.overflowEnabled(), remainderPolicy.overflowDestinationRef(),
                        remainderPolicy.overflowPackingEnabled());
            }
            if (cleanupPolicy != null && cleanupPolicy.packingPositionRef() != null) {
                cleanupPolicy = new TaskCleanupPolicy(cleanupPolicy.destinationRef(),
                        cleanupPolicy.resumeMode(), cleanupPolicy.emptyBoxRefs(), null,
                        cleanupPolicy.emptyBoxWarehouse(), cleanupPolicy.storageExperiments(),
                        cleanupPolicy.yieldMode());
            }
            enabled = false;
            pickupRadius = null;
            cachePolicy = CacheIntakePolicy.DEFAULT;
        } else if (remainderPolicy.overflowDestinationRefs() != null) {
            remainderPolicy = new ClassificationRemainderPolicy(remainderPolicy.unclassifiableEnabled(),
                    remainderPolicy.unclassifiableDestinationRef(), remainderPolicy.overflowEnabled(),
                    remainderPolicy.overflowDestinationRef(), remainderPolicy.overflowPackingEnabled());
        }
        cachePolicy = cachePolicy == null ? CacheIntakePolicy.DEFAULT : cachePolicy;
        if (kind == Kind.PICKUP && cachePolicy.enabled()) {
            String emptyBoxRef = cachePolicy.emptyBoxSourceRef();
            if (emptyBoxRef == null || emptyBoxRef.isBlank()) {
                // Keep legacy pickup saves without an empty-box source disabled on load.
                cachePolicy = new CacheIntakePolicy(false, cachePolicy.mode(),
                        cachePolicy.thresholdPercent(), null, cachePolicy.packingMode());
            } else {
                var parsed = ResourceReference.parse(emptyBoxRef);
                if (parsed.type() != ResourceType.COORDINATE
                        && parsed.type() != ResourceType.REGION
                        && parsed.type() != ResourceType.WAREHOUSE) {
                    throw new IllegalArgumentException("空盒位置必须引用点位、区域或储存区");
                }
                cachePolicy = new CacheIntakePolicy(true, cachePolicy.mode(),
                        cachePolicy.thresholdPercent(), parsed.encode(), cachePolicy.packingMode());
            }
        }
        cleanupPolicy = cleanupPolicy == null || cleanupPolicy.destinationRef() == null
                ? (cleanupPolicy == null ? TaskCleanupPolicy.DEFAULT : cleanupPolicy)
                        .withDestination(cacheLocationRef) : cleanupPolicy;
        if (cleanupPolicy.resumeMode() != TaskResumeMode.RESTART) {
            throw new IllegalArgumentException("自动分类中断后需要重新扫描分类");
        }
        var boxWarehouse = cleanupPolicy.emptyBoxWarehouse();
        if (kind != Kind.PICKUP && boxWarehouse != null && boxWarehouse.enabled()
                && boxWarehouse.warehouseRef().equals(cacheLocationRef)) {
            throw new IllegalArgumentException("空盒仓库和物品来源必须使用不同的位置");
        }
        id = Objects.requireNonNull(id, "id");
        name = requireName(name);
        if (kind == Kind.CLASSIFICATION) {
            detectionCoordinateRef = null;
        } else {
            var detectionRef = ResourceReference.parse(detectionCoordinateRef);
            if (detectionRef.type() != ResourceType.COORDINATE
                    && detectionRef.type() != ResourceType.REGION) {
                throw new IllegalArgumentException("掉落物检测位置必须引用坐标点或区域");
            }
            detectionCoordinateRef = detectionRef.encode();
            if (detectionRef.type() == ResourceType.REGION) {
                pickupRadius = null;
            }
        }
        if (pickupRadius != null && (pickupRadius < MIN_PICKUP_RADIUS
                || pickupRadius > MAX_PICKUP_RADIUS)) {
            throw new IllegalArgumentException(
                    "pickupRadius must be between "
                            + MIN_PICKUP_RADIUS + " and " + MAX_PICKUP_RADIUS
            );
        }
        cacheLocationRef = ResourceReference.parse(cacheLocationRef).encode();
        remainderPolicy.requireSeparateSource(cacheLocationRef);
        if (kind == Kind.CLASSIFICATION && remainderPolicy.overflowDestinationRefs() != null) {
            overflowEnabled = false;
            overflowDestinationRef = "";
        } else if (overflowDestinationRef == null || overflowDestinationRef.isBlank()) {
            if (overflowEnabled) {
                throw new IllegalArgumentException("请选择机器人仓库区域");
            }
            overflowDestinationRef = null;
        } else {
            var destination = ResourceReference.parse(overflowDestinationRef);
            if (destination.type() != ResourceType.REGION
                    && destination.type() != ResourceType.WAREHOUSE) {
                throw new IllegalArgumentException("机器人仓库必须引用容器区域或已有仓库");
            }
            overflowDestinationRef = destination.encode();
            if (cacheLocationRef.equals(overflowDestinationRef)) {
                throw new IllegalArgumentException("机器人仓库与物品来源必须使用不同的位置");
            }
        }
        unstackableRegionRef = unstackableRegionRef == null || unstackableRegionRef.isBlank()
                ? null : requireReference(unstackableRegionRef, ResourceType.REGION,
                        "unstackableRegionRef");
        if (cacheLocationRef.equals(unstackableRegionRef)) {
            throw new IllegalArgumentException("不可堆叠储存区需要使用独立区域");
        }
        classificationAreas = List.copyOf(
                Objects.requireNonNull(
                        classificationAreas,
                        "classificationAreas"
                )
        );
        if (classificationEnabled && classificationAreas.isEmpty() && unstackableRegionRef == null) {
            throw new IllegalArgumentException("请至少选择一个目标分类区");
        }
        long uniqueZones = classificationAreas.stream()
                .map(AutoClassifyAreaDefinition::categoryZoneRef)
                .distinct()
                .count();
        if (uniqueZones != classificationAreas.size()) {
            throw new IllegalArgumentException(
                    "classificationAreas must use unique zones"
            );
        }
        collectionPriority = TaskPriority.NORMAL;
    }

    /** Read-only projection. Keep the original policy on disk until the list is submitted. */
    public ClassificationRemainderPolicy resolvedRemainderPolicy() {
        if (kind != Kind.CLASSIFICATION || remainderPolicy.overflowDestinationRefs() != null) {
            return remainderPolicy;
        }
        var refs = new ArrayList<String>();
        if (overflowEnabled) refs.add(overflowDestinationRef);
        String shared = remainderPolicy.overflowEnabled() ? remainderPolicy.overflowDestinationRef() : null;
        if (shared != null) refs.add(shared);
        return new ClassificationRemainderPolicy(false, shared, remainderPolicy.overflowEnabled(),
                remainderPolicy.overflowDestinationRef(), remainderPolicy.overflowPackingEnabled(), refs);
    }

    /** Null means use the destination's own storage mode. The first overflow route wins ties. */
    public RegionStorageMode legacyOverflowMode(String ref) {
        if (kind != Kind.CLASSIFICATION || remainderPolicy.overflowDestinationRefs() != null) return null;
        if (overflowEnabled && overflowDestinationRef.equals(ref)) {
            return robotWarehouseMixedBoxes ? RegionStorageMode.BOX_MIXED : RegionStorageMode.BOX_PURE;
        }
        return Objects.equals(ref, remainderPolicy.overflowDestinationRef())
                ? legacyUnclassifiableMode() : null;
    }

    public RegionStorageMode legacyUnclassifiableMode() {
        if (kind != Kind.CLASSIFICATION || remainderPolicy.overflowDestinationRefs() != null
                || !remainderPolicy.overflowEnabled()) return null;
        return remainderPolicy.overflowPackingEnabled() ? RegionStorageMode.BOX_MIXED : RegionStorageMode.NORMAL;
    }

    public static final String CLASSIFICATION_MODULE = "CLASSIFY_ITEMS";

    public static boolean isClassificationRound(List<TaskStep> steps) {
        return steps.size() == 1 && CLASSIFICATION_MODULE.equals(steps.getFirst().moduleId());
    }

    public static boolean isPickupRound(List<TaskStep> steps) {
        return steps.size() == 1 && dev.stowling.v2.config.ConfigValidator.DROPPED_ITEM_PICKUP
                .equals(steps.getFirst().moduleId());
    }

    public UUID classificationTaskId() {
        return kind == Kind.CLASSIFICATION ? id : derivedId("classification");
    }

    public UUID interruptionTaskId() {
        return derivedId("interruption");
    }

    public UUID collectionTriggerId() {
        return derivedId("collection-trigger");
    }

    public UUID classificationTriggerId() {
        return derivedId("classification-trigger");
    }

    public UUID derivedId(String role) {
        return UUID.nameUUIDFromBytes(
                (id + ":" + role).getBytes(StandardCharsets.UTF_8)
        );
    }

    private static String requireName(String value) {
        Objects.requireNonNull(value, "name");
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > 80) {
            throw new IllegalArgumentException(
                    "name must contain 1 to 80 characters"
            );
        }
        return trimmed;
    }

    private static String requireReference(
            String value,
            ResourceType expected,
            String field
    ) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        ResourceReference reference = ResourceReference.parse(value);
        if (reference.type() != expected) {
            throw new IllegalArgumentException(
                    field + " must reference " + expected.name()
            );
        }
        return reference.encode();
    }
}
