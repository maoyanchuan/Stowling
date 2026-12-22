package dev.stowling.v2.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryContainerOverrideDefinition;
import dev.stowling.v2.model.CategoryContainerOverrideMode;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskFolderDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.TaskTriggerDefinition;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ConfigValidatorTest {
    @Test
    void collectAndBothDepositFormsRejectRetiredPickupOpenParameter() {
        var point = new CoordinatePoint(UUID.randomUUID(), "Drops", 0, 64, 0);
        var points = Map.of(point.id(), point);
        var key = "pickupFullInventoryOpenFallback";
        for (var step : List.of(
                TaskStep.action(UUID.randomUUID(), ConfigValidator.COLLECT_DROPPED_ITEMS,
                        Map.of(ConfigValidator.AREA_REF, "coordinate:" + point.id(), key, "true")),
                TaskStep.action(UUID.randomUUID(), ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                        Map.of(ConfigValidator.TARGET_REF, "output:container",
                                ConfigValidator.ITEM_SOURCE, "managed", key, "false")),
                TaskStep.action(UUID.randomUUID(), ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                        Map.of(ConfigValidator.ITEM_SOURCE, "collected", key, "true")))) {
            var failure = assertThrows(V2ValidationException.class,
                    () -> ConfigValidator.requireValidStep(step, points));
            assertEquals(step.moduleId() + " has invalid parameters", failure.getMessage());
        }
    }

    @Test
    void refreshCanLoadStaleSelectionsAndStillRequiresATarget() {
        var zone = categoryZone("Storage");
        var region = new RegionDefinition(UUID.randomUUID(), "Cache", 0, 64, 0, 1, 64, 0);
        var values = Map.of("targetRefs", new com.google.gson.Gson().toJson(List.of(
                "region:" + region.id(), "category-zone:" + zone.id())));
        var step = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE, values);
        assertDoesNotThrow(() -> ConfigValidator.requireValidStep(step, Map.of(),
                Map.of(region.id(), region), Map.of(zone.id(), zone)));
        assertDoesNotThrow(() -> ConfigValidator.requireValidStep(step,
                Map.of(), Map.of(region.id(), region), Map.of()));
        assertDoesNotThrow(() -> ConfigValidator.requireValidStep(step,
                Map.of(), Map.of(), Map.of(zone.id(), zone)));
        assertEquals("未选择需要刷新的区域、仓库或分类区", assertThrows(V2ValidationException.class,
                () -> ConfigValidator.requireValidStep(
                TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE, Map.of()),
                Map.of(), Map.of(), Map.of())).getMessage());
        var markers = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE,
                Map.of("targetRef", "category-zone:" + zone.id(), "markerOnly", "true"));
        assertThrows(V2ValidationException.class, () -> ConfigValidator.requireValidStep(
                markers, Map.of(), Map.of(), Map.of()));
    }

    @Test
    void refreshChecksSavedWarehouseAgainstTheDirectory() {
        var point = new CoordinatePoint(UUID.randomUUID(), "箱子", 1, 64, 0);
        var id = UUID.randomUUID();
        var catalog = CoordinateCatalog.EMPTY.editWarehouse(id, "石材", List.of("coordinate:" + point.id()));
        var step = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE,
                Map.of("targetRef", "warehouse:" + id));
        var task = new TaskDefinition(UUID.randomUUID(), "刷新缓存", List.of(step));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point), List.of(task));
        assertDoesNotThrow(() -> ConfigValidator.requireValid(config.withCoordinateCatalog(catalog)));
        assertThrows(V2ValidationException.class, () -> ConfigValidator.requireValid(config));
    }

    @Test
    void independentClassificationRequiresExistingZonesAndABooleanPreprocessingOption() {
        var zone = categoryZone("Storage");
        var region = new RegionDefinition(UUID.randomUUID(), "Source", 0, 64, 0, 1, 64, 0);
        var params = new java.util.LinkedHashMap<String, String>();
        params.put(ConfigValidator.CACHE_LOCATION_REF, "region:" + region.id());
        params.put("targetRefs", new com.google.gson.Gson().toJson(List.of("category-zone:" + zone.id())));
        Runnable validate = () -> ConfigValidator.requireValidStep(TaskStep.action(UUID.randomUUID(),
                dev.stowling.v2.model.AutoClassifyDefinition.CLASSIFICATION_MODULE, params),
                Map.of(), Map.of(region.id(), region), Map.of(zone.id(), zone));
        assertDoesNotThrow(validate::run);
        params.put("sourceBoxPreprocessingEnabled", "yes");
        assertThrows(V2ValidationException.class, validate::run);
        params.put("sourceBoxPreprocessingEnabled", "true");
        assertDoesNotThrow(validate::run);
        params.put("targetRefs", new com.google.gson.Gson().toJson(List.of("category-zone:" + UUID.randomUUID())));
        assertThrows(V2ValidationException.class, validate::run);
    }

    @Test
    void refreshRejectsRemovedFlagsInNewRequests() {
        var zone = categoryZone("Storage");
        for (String field : List.of("reuseSafeHandEnabled", "nearbyRouteEnabled",
                "foodPauseResumeEnabled")) {
            var step = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE,
                    Map.of("targetRef", "category-zone:" + zone.id(), field, "false"));
            assertThrows(V2ValidationException.class, () -> ConfigValidator.requireValidStep(
                    step, Map.of(), Map.of(), Map.of(zone.id(), zone)));
        }
    }

    @Test
    void refreshAcceptsBothCategoryStorageSwitchValuesAndRejectsInvalidValues() {
        var zone = categoryZone("Storage");
        for (String enabled : List.of("true", "false")) {
            var step = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE,
                    Map.of("targetRef", "category-zone:" + zone.id(),
                            "categoryStorageOnlyEnabled", enabled));
            assertDoesNotThrow(() -> ConfigValidator.requireValidStep(step, Map.of(), Map.of(),
                    Map.of(zone.id(), zone)));
            assertDoesNotThrow(() -> ConfigValidator.requireValidStep(step, Map.of(), Map.of(), Map.of()));
        }
        var invalid = TaskStep.action(UUID.randomUUID(), ContainerCacheRefresh.MODULE,
                Map.of("targetRef", "category-zone:" + zone.id(),
                        "categoryStorageOnlyEnabled", "invalid"));
        assertThrows(IllegalArgumentException.class, () -> ConfigValidator.requireValidStep(
                invalid, Map.of(), Map.of(), Map.of(zone.id(), zone)));
    }

    @Test
    void validatesFolderNamesAndTaskAssignments() {
        CoordinatePoint point = point("Home");
        TaskFolderDefinition folder = new TaskFolderDefinition(
                UUID.randomUUID(),
                "Base"
        );
        TaskDefinition plain = task("Travel", step(point.id()));
        TaskDefinition assigned = new TaskDefinition(
                plain.id(),
                plain.name(),
                plain.priority(),
                plain.repeatWhenIdle(),
                plain.steps(),
                plain.interruptionMode(),
                plain.interruptionTaskRef(),
                plain.defaultInterruptionFlow(),
                plain.requeueAfterInterruption(),
                folder.id()
        );
        assertDoesNotThrow(() -> ConfigValidator.requireValid(new AppConfig(
                AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(point),
                List.of(assigned),
                List.of(),
                List.of(),
                List.of(),
                List.of(folder)
        )));
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(new AppConfig(
                        AppConfig.CURRENT_SCHEMA_VERSION,
                        List.of(point),
                        List.of(assigned),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of()
                ))
        );
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(new AppConfig(
                        AppConfig.CURRENT_SCHEMA_VERSION,
                        List.of(point),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(),
                        List.of(
                                folder,
                                new TaskFolderDefinition(
                                        UUID.randomUUID(),
                                        " base "
                                )
                        )
                ))
        );
    }

    @Test
    void validatesTriggerTargetsAndCoordinateReferences() {
        CoordinatePoint point = point("Drops");
        RegionDefinition cache = region("Cache");
        TaskDefinition task = task("Pickup", step(point.id()));
        TaskTriggerDefinition trigger =
                TaskTriggerDefinition.droppedItems(
                        UUID.randomUUID(),
                        "Drops",
                        task.id(),
                        TaskPriority.NORMAL,
                        20,
                        100,
                        point.id(),
                        null
                );
        TaskTriggerDefinition cacheTrigger =
                TaskTriggerDefinition.cacheUpdated(
                        UUID.randomUUID(),
                        "Sort cache",
                        task.id(),
                        TaskPriority.NORMAL,
                        20,
                        100,
                        cache.id()
                );
        AppConfig valid = new AppConfig(
                AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(point),
                List.of(task),
                List.of(cache),
                List.of(),
                List.of(trigger, cacheTrigger)
        );

        assertDoesNotThrow(() -> ConfigValidator.requireValid(valid));
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(new AppConfig(
                        AppConfig.CURRENT_SCHEMA_VERSION,
                        List.of(point),
                        List.of(task),
                        List.of(),
                        List.of(),
                        List.of(TaskTriggerDefinition.cacheUpdated(
                                UUID.randomUUID(),
                                "Missing cache",
                                task.id(),
                                TaskPriority.NORMAL,
                                20,
                                100,
                                UUID.randomUUID()
                        ))
                ))
        );
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(new AppConfig(
                        AppConfig.CURRENT_SCHEMA_VERSION,
                        List.of(point),
                        List.of(task),
                        List.of(),
                        List.of(),
                        List.of(TaskTriggerDefinition.droppedItems(
                                UUID.randomUUID(),
                                "Missing coordinate",
                                task.id(),
                                TaskPriority.NORMAL,
                                20,
                                100,
                                UUID.randomUUID(),
                                null
                        ))
                ))
        );
    }

    @Test
    void trimsCoordinateNamesAndRejectsInvalidLengths() {
        CoordinatePoint point = new CoordinatePoint(
                UUID.randomUUID(),
                " Home ",
                0,
                64,
                0
        );

        assertEquals("Home", point.name());
        assertThrows(
                IllegalArgumentException.class,
                () -> new CoordinatePoint(UUID.randomUUID(), "  ", 0, 64, 0)
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> new CoordinatePoint(
                        UUID.randomUUID(),
                        "x".repeat(81),
                        0,
                        64,
                        0
                )
        );
    }

    @Test
    void validatesOptionalDimensionAndRadius() {
        CoordinatePoint point = new CoordinatePoint(
                UUID.randomUUID(),
                "Home",
                0,
                64,
                0,
                " minecraft:overworld ",
                5
        );

        assertEquals("minecraft:overworld", point.dimension());
        assertEquals(5, point.radius());
        assertThrows(
                IllegalArgumentException.class,
                () -> new CoordinatePoint(
                        UUID.randomUUID(),
                        "Home",
                        0,
                        64,
                        0,
                        "overworld",
                        5
                )
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> new CoordinatePoint(
                        UUID.randomUUID(),
                        "Home",
                        0,
                        64,
                        0,
                        "minecraft:overworld",
                        129
                )
        );
    }

    @Test
    void rejectsCoordinateNamesThatDifferOnlyByCaseAndWhitespace() {
        AppConfig config = config(
                List.of(
                        new CoordinatePoint(UUID.randomUUID(), "Home", 0, 64, 0),
                        new CoordinatePoint(UUID.randomUUID(), " home ", 1, 64, 1)
                ),
                List.of()
        );

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(config)
        );
    }

    @Test
    void rejectsTaskNamesThatDifferOnlyByCaseAndWhitespace() {
        CoordinatePoint point = point("Home");
        TaskDefinition first = task("Travel", step(point.id()));
        TaskDefinition second = task(" travel ", step(point.id()));

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(config(
                        List.of(point),
                        List.of(first, second)
                ))
        );
    }

    @Test
    void rejectsRegionNamesThatDifferOnlyByCaseAndWhitespace() {
        RegionDefinition first = region("Farm");
        RegionDefinition second = region(" farm ");

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(new AppConfig(
                        AppConfig.CURRENT_SCHEMA_VERSION,
                        List.of(),
                        List.of(),
                        List.of(first, second)
                ))
        );
    }

    @Test
    void requiresAtLeastOneTaskStep() {
        assertThrows(
                IllegalArgumentException.class,
                () -> new TaskDefinition(UUID.randomUUID(), "Travel", List.of())
        );
    }

    @Test
    void rejectsUnknownTaskModule() {
        CoordinatePoint point = point("Home");
        TaskStep step = new TaskStep(
                UUID.randomUUID(),
                "UNKNOWN_MODULE",
                Map.of(ConfigValidator.COORDINATE_ID, point.id().toString())
        );

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(config(
                        List.of(point),
                        List.of(task("Travel", step))
                ))
        );
    }

    @Test
    void rejectsUnexpectedModuleParameter() {
        CoordinatePoint point = point("Home");
        TaskStep step = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.MOVE_TO_COORDINATE,
                Map.of(
                        ConfigValidator.COORDINATE_ID,
                        point.id().toString(),
                        "radius",
                        "3"
                )
        );

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(config(
                        List.of(point),
                        List.of(task("Travel", step))
                ))
        );
    }

    @Test
    void rejectsMissingCoordinateReference() {
        TaskStep step = step(UUID.randomUUID());

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(config(
                        List.of(),
                        List.of(task("Travel", step))
                ))
        );
    }

    @Test
    void acceptsAValidMoveToCoordinateTask() {
        CoordinatePoint point = point("Home");

        ConfigValidator.requireValid(config(
                List.of(point),
                List.of(task("Travel", step(point.id())))
        ));
    }

    @Test
    void acceptsWaitCollectScanAndDepositChain() {
        CoordinatePoint point = point("Drop");
        RegionDefinition region = region("Storage");
        TaskDefinition task = new TaskDefinition(
                UUID.randomUUID(),
                "Collect and store",
                List.of(
                        new TaskStep(
                                UUID.randomUUID(),
                                ConfigValidator.WAIT_FOR_DROPPED_ITEMS,
                                Map.of(
                                        ConfigValidator.COORDINATE_ID,
                                        point.id().toString(),
                                        ConfigValidator.TIMEOUT_SECONDS,
                                        "60"
                                )
                        ),
                        new TaskStep(
                                UUID.randomUUID(),
                                ConfigValidator.COLLECT_DROPPED_ITEMS,
                                Map.of(
                                        ConfigValidator.COORDINATE_ID,
                                        point.id().toString()
                                )
                        ),
                        new TaskStep(
                                UUID.randomUUID(),
                                ConfigValidator.SCAN_CONTAINERS_IN_REGION,
                                Map.of(
                                        ConfigValidator.REGION_ID,
                                        region.id().toString()
                                )
                        ),
                        new TaskStep(
                                UUID.randomUUID(),
                                ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                                Map.of(
                                        ConfigValidator.SCAN_SOURCE,
                                        "previous-scan",
                                        ConfigValidator.ITEM_SOURCE,
                                        "collected-this-run",
                                        ConfigValidator.FILL_MODE,
                                        "nearest-first"
                                )
                        )
                )
        );

        ConfigValidator.requireValid(new AppConfig(
                AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(point),
                List.of(task),
                List.of(region)
        ));
    }

    @Test
    void acceptsUnifiedAreaCollectionAndParameterlessDeposit() {
        CoordinatePoint point = point("Drop");
        RegionDefinition region = region("Storage");
        TaskDefinition task = new TaskDefinition(
                UUID.randomUUID(),
                "Simplified cache task",
                List.of(
                        new TaskStep(
                                UUID.randomUUID(),
                                ConfigValidator.COLLECT_DROPPED_ITEMS,
                                Map.of(
                                        ConfigValidator.AREA_REFERENCE,
                                        "coordinate:" + point.id()
                                )
                        ),
                        new TaskStep(
                                UUID.randomUUID(),
                                ConfigValidator.SCAN_CONTAINERS_IN_REGION,
                                Map.of(
                                        ConfigValidator.REGION_ID,
                                        region.id().toString()
                                )
                        ),
                        new TaskStep(
                                UUID.randomUUID(),
                                ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                                Map.of()
                        )
                )
        );

        ConfigValidator.requireValid(new AppConfig(
                AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(point),
                List.of(task),
                List.of(region)
        ));
    }

    @Test
    void rejectsUnknownAreaReference() {
        TaskStep step = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.COLLECT_DROPPED_ITEMS,
                Map.of(
                        ConfigValidator.AREA_REFERENCE,
                        "region:" + UUID.randomUUID()
                )
        );

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValidStep(
                        step,
                        Map.of(),
                        Map.of()
                )
        );
    }

    @Test
    void rejectsLegacyCacheSortWithoutExpandedCategoryZone() {
        RegionDefinition source = region("Source");
        RegionDefinition cache = region("Cache");
        TaskStep collect = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.COLLECT_DROPPED_ITEMS_IN_REGION,
                Map.of(ConfigValidator.REGION_ID, source.id().toString())
        );
        TaskStep sort = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.SORT_CACHE_ITEMS,
                Map.of(
                        ConfigValidator.CACHE_REGION_ID,
                        cache.id().toString(),
                        ConfigValidator.SCAN_SOURCE,
                        "previous-scan"
                )
        );
        Map<UUID, RegionDefinition> regions = Map.of(
                source.id(),
                source,
                cache.id(),
                cache
        );

        ConfigValidator.requireValidStep(collect, Map.of(), regions);
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValidStep(sort, Map.of(), regions)
        );
    }

    @Test
    void validatesCategoryZoneSortContracts() {
        RegionDefinition cache = region("Cache");
        CategoryZoneDefinition zone = categoryZone("A");
        TaskStep step = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.SORT_CACHE_ITEMS_BY_CATEGORY_ZONE,
                Map.of(
                        ConfigValidator.CACHE_REGION_ID,
                        cache.id().toString(),
                        ConfigValidator.CATEGORY_ZONE_ID,
                        zone.id().toString()
                )
        );

        ConfigValidator.requireValidStep(
                step,
                Map.of(),
                Map.of(cache.id(), cache),
                Map.of(zone.id(), zone)
        );
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValidStep(
                        step,
                        Map.of(),
                        Map.of(cache.id(), cache),
                        Map.of()
                )
        );
    }

    @Test
    void validatesCategoryMarkerCacheRefreshContract() {
        CategoryZoneDefinition zone = categoryZone("A");
        TaskStep step = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.REFRESH_CATEGORY_MARKER_CACHE,
                Map.of(
                        ConfigValidator.CATEGORY_ZONE_ID,
                        zone.id().toString()
                )
        );

        ConfigValidator.requireValidStep(
                step,
                Map.of(),
                Map.of(),
                Map.of(zone.id(), zone)
        );
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValidStep(
                        step,
                        Map.of(),
                        Map.of(),
                        Map.of()
                )
        );
    }

    @Test
    void autoEatChecksSourceTypesAndDirectoryMembership() {
        var region = new RegionDefinition(UUID.randomUUID(), "食物区", 1, 64, 0, 2, 64, 0);
        String area = "region:" + region.id();
        UUID warehouse = UUID.randomUUID(), folder = UUID.randomUUID();
        var catalog = dev.stowling.v2.model.CoordinateCatalog.EMPTY.editWarehouse(warehouse, "仓库", List.of(area))
                .editFolder(folder, "食物").move(area, folder);
        for (var ref : List.of(area, "warehouse:" + warehouse, "folder:" + folder, "output:storage",
                "task:" + UUID.randomUUID(), "region:invalid", "region:" + UUID.randomUUID(),
                "warehouse:" + UUID.randomUUID(), "folder:" + UUID.randomUUID())) {
            var step = TaskStep.action(UUID.randomUUID(), ConfigValidator.AUTO_EAT,
                    Map.of("foodItemId", "minecraft:bread", "foodLevelThreshold", "15", "targetRef", ref));
            var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(),
                    List.of(new TaskDefinition(UUID.randomUUID(), "午餐", List.of(step))), List.of(region), List.of())
                    .withCoordinateCatalog(catalog);
            if (config.coordinateBookmarkIds().contains(ref)) {
                assertDoesNotThrow(() -> ConfigValidator.requireValid(config));
            } else {
                assertThrows(V2ValidationException.class, () -> ConfigValidator.requireValid(config), ref);
            }
        }
    }

    @Test
    void validatesAutoEatCoordinateFoodAndThreshold() {
        CoordinatePoint point = point("Eating");
        TaskStep valid = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.AUTO_EAT_AT_COORDINATE,
                Map.of(
                        ConfigValidator.COORDINATE_ID,
                        point.id().toString(),
                        ConfigValidator.FOOD_ITEM_ID,
                        "minecraft:bread",
                        ConfigValidator.FOOD_LEVEL_THRESHOLD,
                        "17"
                )
        );

        ConfigValidator.requireValidStep(
                valid,
                Map.of(point.id(), point)
        );
        TaskStep missingCoordinate = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.AUTO_EAT_AT_COORDINATE,
                Map.of(
                        ConfigValidator.COORDINATE_ID,
                        UUID.randomUUID().toString(),
                        ConfigValidator.FOOD_ITEM_ID,
                        "minecraft:bread"
                )
        );
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValidStep(
                        missingCoordinate,
                        Map.of(point.id(), point)
                )
        );
    }

    @Test
    void rejectsUnknownRegionReferenceAndInvalidIntegerParameter() {
        RegionDefinition region = region("Storage");
        TaskStep missingRegion = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.SCAN_CONTAINERS_IN_REGION,
                Map.of(ConfigValidator.REGION_ID, UUID.randomUUID().toString())
        );
        TaskStep badVolume = new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.SCAN_CONTAINERS_IN_REGION,
                Map.of(
                        ConfigValidator.REGION_ID,
                        region.id().toString(),
                        ConfigValidator.MAX_VOLUME,
                        "0"
                )
        );

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(new AppConfig(
                        AppConfig.CURRENT_SCHEMA_VERSION,
                        List.of(),
                        List.of(task("Missing", missingRegion)),
                        List.of(region)
                ))
        );
        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(new AppConfig(
                        AppConfig.CURRENT_SCHEMA_VERSION,
                        List.of(),
                        List.of(task("Bad volume", badVolume)),
                        List.of(region)
                ))
        );
    }

    @Test
    void rejectsContainerOverridesOutsideTheStorageArea() {
        CategoryBindingDefinition binding = new CategoryBindingDefinition(
                UUID.randomUUID(),
                new AreaBounds(7, -34, 7, 18, -34, 7),
                new AreaBounds(7, -34, 5, 18, -34, 6),
                "DIRECT_BLOCK_ID",
                List.of(),
                List.of(new CategoryContainerOverrideDefinition(
                        UUID.randomUUID(),
                        new BlockPosition(8, -34, 1),
                        CategoryContainerOverrideMode.ADD,
                        List.of("minecraft:oak_planks")
                ))
        );
        AppConfig config = new AppConfig(
                AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(),
                List.of(),
                List.of(),
                List.of(new CategoryZoneDefinition(
                        UUID.randomUUID(),
                        "A",
                        List.of(binding)
                ))
        );

        assertThrows(
                V2ValidationException.class,
                () -> ConfigValidator.requireValid(config)
        );
    }

    private static AppConfig config(
            List<CoordinatePoint> coordinates,
            List<TaskDefinition> tasks
    ) {
        return new AppConfig(
                AppConfig.CURRENT_SCHEMA_VERSION,
                coordinates,
                tasks
        );
    }

    private static CoordinatePoint point(String name) {
        return new CoordinatePoint(UUID.randomUUID(), name, 0, 64, 0);
    }

    private static RegionDefinition region(String name) {
        return new RegionDefinition(
                UUID.randomUUID(),
                name,
                0,
                64,
                0,
                10,
                70,
                10
        );
    }

    private static TaskDefinition task(String name, TaskStep step) {
        return new TaskDefinition(UUID.randomUUID(), name, List.of(step));
    }

    private static TaskStep step(UUID coordinateId) {
        return new TaskStep(
                UUID.randomUUID(),
                ConfigValidator.MOVE_TO_COORDINATE,
                Map.of(ConfigValidator.COORDINATE_ID, coordinateId.toString())
        );
    }

    private static CategoryZoneDefinition categoryZone(String name) {
        return new CategoryZoneDefinition(
                UUID.randomUUID(),
                name,
                List.of(new CategoryBindingDefinition(
                        UUID.randomUUID(),
                        new AreaBounds(7, -34, 7, 18, -34, 7),
                        new AreaBounds(7, -34, 5, 18, -34, 6),
                        "DIRECT_BLOCK_ID"
                ))
        );
    }
}
