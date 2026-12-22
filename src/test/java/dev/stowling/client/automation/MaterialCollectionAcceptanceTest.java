package dev.stowling.client.automation;

import static dev.stowling.client.automation.MaterialCollectionWorld.DELIVERY;
import static dev.stowling.client.automation.MaterialCollectionWorld.OUTSIDE;
import static dev.stowling.client.automation.MaterialCollectionWorld.SAMPLE;
import static dev.stowling.client.automation.MaterialCollectionWorld.SITE;
import static dev.stowling.client.automation.MaterialCollectionWorld.SOURCE;
import static dev.stowling.client.automation.MaterialCollectionWorld.SUPPLY;
import static dev.stowling.client.automation.MaterialCollectionWorld.counts;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.domain.BlockPosition;
import dev.stowling.client.automation.MaterialCollectionWorld.Fault;
import dev.stowling.client.automation.MaterialCollectionWorld.Visit;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.TaskFolderDefinition;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.TaskCleanupPolicy;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskInterruptionMode;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskResumeMode;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskRunState;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(MaterialCollectionWorld.GameFixture.class)
class MaterialCollectionAcceptanceTest {
    private static final String GLASS = "minecraft:glass";
    private static final RegionDefinition AREA = new RegionDefinition(UUID.randomUUID(), "取料区", 2, 64, 0, 3, 64, 0);
    private static final String REGION = "region:" + AREA.id();
    // The sample is also inside the storage bounds, so merely scanning the bounds cannot pass.
    private static final CategoryZoneDefinition ZONE = new CategoryZoneDefinition(UUID.randomUUID(), "分类区",
            List.of(new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(1, 64, 0, 1, 64, 0),
                    new AreaBounds(1, 64, 0, 2, 64, 0), ContainerContentsCategoryRule.ID)));
    private static final CoordinatePoint TARGET = point("交付箱", DELIVERY), BOXES = point("空盒供应", SUPPLY);
    private static final RegionDefinition DELIVERY_AREA = new RegionDefinition(UUID.randomUUID(), "交付区",
            12, 64, 0, 13, 64, 0);
    private static final RegionDefinition BOX_AREA = new RegionDefinition(UUID.randomUUID(), "空盒仓库",
            14, 64, 0, 15, 64, 0);
    private final MaterialCollectionWorld world = new MaterialCollectionWorld();
    private RegionDefinition deliveryArea = DELIVERY_AREA;
    private RegionDefinition sourceArea = AREA;
    private final UUID taskId = UUID.randomUUID();
    @TempDir Path directory;
    private TaskRunManager manager;
    private V2ControlServiceImpl service;

    @BeforeAll static void initializeItems() { MinecraftTestBootstrap.initialize(); }

    @BeforeEach void setUp() {
        world.chest(DELIVERY);
        world.chest(SOURCE);
        world.chest(SUPPLY);
        manager = world.manager(directory);
    }

    private static CoordinatePoint point(String name, BlockPosition p) {
        return new CoordinatePoint(UUID.randomUUID(), name, p.x(), p.y(), p.z());
    }

    private static RegionDefinition storage(RegionDefinition region, boolean enabled, RegionStorageMode mode) {
        return new RegionDefinition(region.id(), region.name(), region.firstX(), region.firstY(), region.firstZ(),
                region.secondX(), region.secondY(), region.secondZ(), enabled, mode);
    }

    private void actions(int boxes, int openings, int pickups, int deposits) {
        assertEquals(boxes, world.placements, world.visits::toString);
        assertEquals(boxes, world.recoveries);
        assertEquals(openings, world.opens.size(), world.opens::toString);
        assertEquals(pickups, offers(SOURCE, true).size(), world.visits::toString);
        assertEquals(deposits, offers(DELIVERY, false).size(), world.visits::toString);
    }

    private void twoMaterials(boolean boxed, boolean pure) {
        world.chest(SOURCE, glass(8), new ItemStack(Items.STONE, 5));
        world.chest(SUPPLY, new ItemStack(Items.SHULKER_BOX), new ItemStack(Items.SHULKER_BOX));
        save("{\"minecraft:glass\":8,\"minecraft:stone\":5}", REGION, Map.of(
                "targetRef", "region:" + DELIVERY_AREA.id(), "boxedDelivery", Boolean.toString(boxed),
                "singleMaterialBoxes", Boolean.toString(pure), "deliveryMode", "INDEPENDENT"));
        run(TaskRunState.SUCCEEDED);
        var history = manager.materialHistory().forTask(taskId).getFirst();
        assertEquals(Map.of(GLASS, 8, "minecraft:stone", 5), history.delivered());
        assertEquals(history.delivered(), history.chests().getFirst().items());
        assertEquals(Map.of(), history.remaining());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void disabledStorageUsesTaskDefaults(boolean boxed) {
        deliveryArea = storage(DELIVERY_AREA, false, RegionStorageMode.BOX_PURE);
        twoMaterials(boxed, false);
        var history = manager.materialHistory().forTask(taskId).getFirst();
        assertEquals(boxed ? "混杂盒" : "散装", history.packing());
        if (boxed) {
            assertEquals(1, stock(DELIVERY).size());
            assertEquals(history.delivered(), MinecraftDroppedItemObserver.boxContents(world.containers.get(DELIVERY).getItem(0)));
        } else assertEquals(history.delivered(), stock(DELIVERY));
        actions(boxed ? 1 : 0, boxed ? 8 : 4, 2, 1);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void pureStorageOverridesLooseAndMixed(boolean boxed) {
        deliveryArea = storage(DELIVERY_AREA, true, RegionStorageMode.BOX_PURE);
        twoMaterials(boxed, false);
        assertEquals("纯净盒", manager.materialHistory().forTask(taskId).getFirst().packing());
        assertEquals(java.util.Set.of(Map.of(GLASS, 8), Map.of("minecraft:stone", 5)),
                world.containers.get(DELIVERY).getItems().stream().filter(s -> !s.isEmpty())
                        .map(MinecraftDroppedItemObserver::boxContents).collect(java.util.stream.Collectors.toSet()));
        assertEquals(1, offers(SUPPLY, true).size());
        actions(2, 10, 2, 2);
    }

    @Test void normalStorageOverridesBoxed() {
        deliveryArea = storage(DELIVERY_AREA, true, RegionStorageMode.NORMAL);
        twoMaterials(true, true);
        assertEquals("散装", manager.materialHistory().forTask(taskId).getFirst().packing());
        assertEquals(Map.of(GLASS, 8, "minecraft:stone", 5), stock(DELIVERY));
        assertTrue(offers(SUPPLY, true).isEmpty());
        actions(0, 4, 2, 1);
    }

    @ParameterizedTest @ValueSource(strings = {"TOP_UP", "APPEND", "INDEPENDENT"})
    void storageUsesExistingHalfOnlyForSharedDeliveries(String mode) {
        deliveryArea = storage(DELIVERY_AREA, true, RegionStorageMode.BOX_PURE);
        var half = named(new ItemStack(Items.SHULKER_BOX), "原有半盒");
        half.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(glass(3))));
        world.chest(DELIVERY, half);
        var second = MaterialCollectionWorld.at(13);
        world.chest(second);
        var empty = new ItemStack(Items.DYED_SHULKER_BOX.blue());
        world.chest(SUPPLY, empty);
        world.chest(SOURCE, glass(10));
        save("{\"minecraft:glass\":10}", REGION, Map.of("deliveryMode", mode,
                "targetRef", "region:" + DELIVERY_AREA.id()));
        run(TaskRunState.SUCCEEDED);
        boolean separate = mode.equals("INDEPENDENT");
        int delivered = mode.equals("TOP_UP") ? 7 : 10;
        var history = manager.materialHistory().forTask(taskId).getFirst();
        assertEquals(Map.of(GLASS, delivered), history.delivered());
        assertEquals(separate ? second : DELIVERY, history.chests().getFirst().position());
        assertEquals(Map.of(GLASS, delivered), history.chests().getFirst().items());
        assertBox(DELIVERY, half, separate ? 3 : delivered + 3);
        if (separate) assertBox(second, empty, 10);
        else assertTrue(stock(second).isEmpty());
        assertEquals(separate ? 1 : 0, offers(SUPPLY, true).size());
        assertEquals(separate ? 0 : 1, offers(DELIVERY, true).size());
        assertEquals(separate ? 1 : 0, offers(second, false).size());
        actions(1, separate ? 8 : mode.equals("TOP_UP") ? 7 : 5, 1, separate ? 0 : 1);
    }

    @Test void savedWarehouseUnpacksTwoMaterialsInOneVisitToTheBox() {
        sourceArea = storage(AREA, true, RegionStorageMode.BOX_MIXED);
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(glass(12), new ItemStack(Items.STONE, 5))));
        world.chest(SOURCE, box);
        var warehouseId = UUID.randomUUID();
        var catalog = CoordinateCatalog.EMPTY.editWarehouse(warehouseId, "材料仓库", List.of(REGION, "region:" + BOX_AREA.id()));
        save("{\"minecraft:glass\":8,\"minecraft:stone\":5}", "warehouse:" + warehouseId, Map.of(), List.of(ZONE), catalog);
        run(TaskRunState.SUCCEEDED);
        assertBox(SOURCE, box, 4);
        assertEquals(Map.of(GLASS, 8, "minecraft:stone", 5), stock(DELIVERY));
        assertEquals(List.of(Map.of(GLASS, 8, "minecraft:stone", 5)), offers(SITE, true));
        assertEquals(1, offers(SOURCE, false).size());
        actions(1, 6, 2, 1);
    }

    @Test void forcedBoxStorageStopsWhenOutOfShells() {
        deliveryArea = storage(DELIVERY_AREA, true, RegionStorageMode.BOX_MIXED);
        world.chest(SOURCE, glass(8));
        save("{\"minecraft:glass\":8}", REGION, Map.of("targetRef", "region:" + DELIVERY_AREA.id()));
        reports(run(TaskRunState.INTERRUPTION_FAILED), "缺少可用空盒", "未交 {minecraft:glass=8}");
        assertTrue(stock(DELIVERY).isEmpty());
        assertEquals(Map.of(GLASS, 8), counts(world.backpack));
        actions(0, 4, 1, 0);
    }

    @Test void fullBoxStorageCannotReceiveLooseItemsDuringCleanup() {
        deliveryArea = storage(DELIVERY_AREA, true, RegionStorageMode.BOX_PURE);
        var full = new ItemStack[27];
        java.util.Arrays.setAll(full, i -> new ItemStack(Items.DIRT, 64));
        world.chest(DELIVERY, full);
        world.chest(SOURCE, glass(8));
        world.chest(SUPPLY, new ItemStack(Items.SHULKER_BOX));
        var target = "region:" + deliveryArea.id();
        save("{\"minecraft:glass\":8}", REGION, Map.of("targetRef", target), List.of(ZONE), CoordinateCatalog.EMPTY,
                new TaskCleanupPolicy(target, TaskResumeMode.RESTART, List.of("coordinate:" + BOXES.id()), null));
        reports(run(TaskRunState.INTERRUPTION_FAILED), "没有可用空间", "未交 {minecraft:glass=8}");
        assertEquals(Map.of("minecraft:dirt", 27 * 64), stock(DELIVERY));
        assertEquals(Map.of(GLASS, 8), counts(world.backpack));
        assertEquals(List.of(DELIVERY, SOURCE, DELIVERY), world.opens);
        actions(0, 3, 1, 0);
    }

    private void save(String materials, String source, Map<String, String> options) {
        save(materials, source, options, List.of(ZONE), CoordinateCatalog.EMPTY);
    }

    private void save(String materials, String source, Map<String, String> options,
            List<CategoryZoneDefinition> zones, CoordinateCatalog catalog) {
        save(materials, source, options, zones, catalog, new TaskCleanupPolicy(null, TaskResumeMode.RESTART,
                List.of("coordinate:" + BOXES.id()), null));
    }

    private void save(String materials, String source, Map<String, String> options,
            List<CategoryZoneDefinition> zones, CoordinateCatalog catalog, TaskCleanupPolicy policy) {
        var params = new LinkedHashMap<>(options);
        params.put("materials", materials);
        params.putIfAbsent("targetRef", "coordinate:" + TARGET.id());
        if (source != null) params.put("sourceZoneRef", source);
        var step = TaskStep.action(UUID.randomUUID(), MaterialRequirements.MODULE, params);
        var task = new TaskDefinition(taskId, "自动收集材料", TaskPriority.NORMAL, false,
                List.of(step), TaskInterruptionMode.NONE, null, false, false, null, policy);
        var store = new ConfigStore(directory.resolve("tasks.json"));
        var initial = store.loadOrReset();
        store.save(initial.revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(TARGET, BOXES), List.of(task), List.of(sourceArea, BOX_AREA, deliveryArea), zones).withCoordinateCatalog(catalog));
        service = new V2ControlServiceImpl(store, manager, List::of);
    }

    @Test void firstOrdinaryRegionWinsEvenAfterCategoryAndBeforeCloserRegion() {
        var preferred = new BlockPosition(15, 64, 0);
        world.chest(preferred, glass(4));
        world.chest(SOURCE, glass(60));
        world.chest(SAMPLE, glass(64));
        save("{\"minecraft:glass\":10}", null, Map.of("sourceZoneRefs",
                "[\"category-zone:" + ZONE.id() + "\",\"region:" + BOX_AREA.id()
                        + "\",\"" + REGION + "\"]"));
        run(TaskRunState.SUCCEEDED);
        assertEquals(Map.of(), stock(preferred));
        assertEquals(Map.of(GLASS, 54), stock(SOURCE));
        assertEquals(Map.of(GLASS, 10), stock(DELIVERY));
        assertTrue(offers(SAMPLE, true).isEmpty());
    }

    @Test void folderCombinesTwoZonesAndIgnoresDuplicateSelectionAndSamples() {
        var folder = new TaskFolderDefinition(UUID.randomUUID(), "材料");
        var other = new CategoryZoneDefinition(UUID.randomUUID(), "副区",
                List.of(new CategoryBindingDefinition(UUID.randomUUID(), new AreaBounds(8, 64, 0, 8, 64, 0),
                        new AreaBounds(9, 64, 0, 9, 64, 0), ContainerContentsCategoryRule.ID)));
        String first = "category-zone:" + ZONE.id(), second = "category-zone:" + other.id();
        var catalog = new CoordinateCatalog(List.of(folder), List.of(),
                Map.of(first, folder.id(), second, folder.id()), List.of(first, second));
        world.chest(SAMPLE, glass(64));
        world.chest(SOURCE, glass(4));
        world.chest(OUTSIDE, glass(9));
        save("{\"minecraft:glass\":10}", null, Map.of("sourceZoneRefs",
                "[\"folder:" + folder.id() + "\",\"" + first + "\"]"), List.of(ZONE, other), catalog);
        run(TaskRunState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 10), stock(DELIVERY));
        assertEquals(Map.of(), stock(SOURCE));
        assertEquals(Map.of(GLASS, 3), stock(OUTSIDE));
        assertTrue(offers(SAMPLE, true).isEmpty());
    }

    @ParameterizedTest @ValueSource(strings = {"INDEPENDENT", "APPEND", "TOP_UP"})
    void routesDeliveryFromTheCurrentPosition(String mode) {
        manager = world.manager(directory, new dev.stowling.v2.runtime.modules.PickupScan() {
            public net.minecraft.world.phys.Vec3 playerPosition() {
                return new net.minecraft.world.phys.Vec3(14, 64, 0);
            }
        });
        var second = MaterialCollectionWorld.at(13);
        world.chest(second);
        world.chest(SOURCE, glass(10));
        save("{\"minecraft:glass\":10}", REGION, Map.of("deliveryMode", mode,
                "targetRef", "region:" + DELIVERY_AREA.id()));
        run(TaskRunState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 10), stock(second));
        assertTrue(stock(DELIVERY).isEmpty());
    }

    @Test void consecutiveRunsKeepTheirChestsSeparateAndReuseAnEmptiedChest() {
        var second = MaterialCollectionWorld.at(13);
        world.chest(second);
        world.chest(SOURCE, glass(30));
        save("{}", REGION, Map.of("deliveryMode", "INDEPENDENT", "manualMaterials", "{\"minecraft:glass\":10}",
                "targetRef", "region:" + DELIVERY_AREA.id()));
        run(TaskRunState.SUCCEEDED);
        run(TaskRunState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 10), stock(DELIVERY));
        assertEquals(Map.of(GLASS, 10), stock(second));
        world.chest(DELIVERY);
        run(TaskRunState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 10), stock(DELIVERY));
        assertEquals(Map.of(GLASS, 10), stock(second));
        var records = manager.materialHistory().forTask(taskId);
        assertEquals(3, records.size());
        assertEquals(DELIVERY, records.getFirst().chests().getFirst().position());
        assertNotEquals(records.get(1).chests().getFirst().position(), records.get(2).chests().getFirst().position());
    }

    @Test void independentWaitsForEmptyChestAndDoesNotDeductOldItems() {
        world.chest(DELIVERY, glass(18));
        world.chest(SOURCE, glass(10));
        save("{\"minecraft:glass\":10}", REGION, Map.of("deliveryMode", "INDEPENDENT"));
        var id = service.runTask(taskId).runId();
        for (int i = 0; i < 30; i++) manager.tick();
        assertTrue(offers(SOURCE, true).isEmpty());
        assertEquals(TaskRunState.QUEUED, manager.pendingTask(taskId).orElseThrow().state());
        assertEquals(Map.of(GLASS, 18), stock(DELIVERY));
        world.chest(DELIVERY);
        for (int i = 0; i < 590; i++) manager.tick();
        finish(id, TaskRunState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 10), stock(DELIVERY));
        assertEquals(Map.of(), stock(SOURCE));
    }

    private UUID yieldAfterFirstDelivery() {
        return yieldAfterFirstDelivery(false);
    }

    private UUID yieldAfterFirstDelivery(boolean boxed) {
        world.chest(SOURCE, glass(12), new ItemStack(Items.STONE, 9));
        if (boxed) world.chest(SUPPLY, new ItemStack(Items.SHULKER_BOX), new ItemStack(Items.SHULKER_BOX));
        save("{\"minecraft:glass\":12,\"minecraft:stone\":9}", REGION, Map.of("deliveryMode", "INDEPENDENT",
                "boxedDelivery", Boolean.toString(boxed)));
        var id = service.runTask(taskId).runId();
        var move = new TaskDefinition(UUID.randomUUID(), "等待任务", List.of(
                TaskStep.action(UUID.randomUUID(), "MOVE_TO_COORDINATE", Map.of("targetRef", "coordinate:" + TARGET.id()))));
        var other = manager.start(move, List.of(TARGET));
        for (int i = 0; i < 100 && manager.status().orElseThrow().runId().equals(id); i++) manager.tick();
        assertEquals(other.runId(), manager.status().orElseThrow().runId());
        assertEquals(id, manager.queued().getFirst().runId());
        assertEquals(1, stock(DELIVERY).size());
        assertTrue(counts(world.backpack).isEmpty());
        return id;
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void resumeIndependentReusesItsPhysicalChestWithoutRepeatingCredit(boolean boxed) {
        var id = yieldAfterFirstDelivery(boxed);
        finish(id, TaskRunState.SUCCEEDED);
        var entries = manager.materialHistory().forTask(taskId);
        assertEquals(1, entries.size());
        var history = entries.getFirst();
        assertEquals(Map.of(GLASS, 12, "minecraft:stone", 9), history.delivered());
        assertEquals(Map.of(), history.remaining());
        assertEquals(1, history.chests().size());
        assertEquals(history.delivered(), history.chests().getFirst().items());
        assertEquals(2, stock(DELIVERY).size());
        assertTrue(stock(SOURCE).isEmpty());
        actions(boxed ? 2 : 0, boxed ? 14 : 6, 2, 2);
    }

    @Test void stagedHandoffWaitsWhenAnUnrelatedItemAppearsInTheOnlyChest() {
        var id = yieldAfterFirstDelivery();
        world.chest(DELIVERY, new ItemStack(Items.DIRT, 1));
        for (int i = 0; i < 40; i++) manager.tick();
        assertEquals(TaskRunState.QUEUED, manager.pendingTask(taskId).orElseThrow().state());
        assertEquals(Map.of("minecraft:dirt", 1), stock(DELIVERY));
        assertEquals(1, offers(SOURCE, true).size());
        world.chest(DELIVERY);
        for (int i = 0; i < 580; i++) manager.tick();
        finish(id, TaskRunState.SUCCEEDED);
        assertEquals(1, stock(DELIVERY).size());
        assertEquals(2, offers(SOURCE, true).size());
    }

    @Test void stagedHandoffDeliversBeforeYieldAndDoesNotReplaceWhatPlayerTook() {
        var id = yieldAfterFirstDelivery();
        world.chest(DELIVERY);
        finish(id, TaskRunState.SUCCEEDED);
        assertEquals(1, stock(DELIVERY).size());
        assertTrue(stock(SOURCE).isEmpty());
        assertEquals(2, offers(SOURCE, true).size());
    }

    @Test void appendDeliversFullAmountDespiteExistingStock() {
        world.chest(DELIVERY, glass(18));
        world.chest(SOURCE, glass(10));
        save("{\"minecraft:glass\":10}", REGION, Map.of("deliveryMode", "APPEND"));
        run(TaskRunState.SUCCEEDED);
        assertEquals(Map.of(GLASS, 28), stock(DELIVERY));
    }

    private void glassTask(int wanted, boolean boxed) {
        save("{\"minecraft:glass\":" + wanted + "}", REGION, Map.of("boxedDelivery", Boolean.toString(boxed)));
    }

    private TaskRunSnapshot finish(UUID runId, TaskRunState expected) {
        for (int i = 0; i < 200; i++) {
            manager.tick();
            var run = manager.runs().stream().filter(r -> r.runId().equals(runId)).findFirst().orElseThrow();
            switch (run.state()) {
                case QUEUED, RUNNING, WAITING, INTERRUPTING -> { }
                default -> {
                    assertEquals(expected, run.state(), run::message);
                    return run;
                }
            }
        }
        throw new AssertionError("未收到终态：" + manager.runs());
    }

    private TaskRunSnapshot run(TaskRunState expected) {
        return finish(service.runTask(taskId).runId(), expected);
    }

    private static void reports(TaskRunSnapshot run, String... fragments) {
        for (var fragment : fragments) assertTrue(run.message().contains(fragment), run::message);
    }

    private static ItemStack glass(int count) { return new ItemStack(Items.GLASS, count); }

    private static ItemStack named(ItemStack stack, String name) {
        stack.set(DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    private Map<String, Integer> stock(BlockPosition at) { return counts(world.containers.get(at)); }

    private List<Map<String, Integer>> offers(BlockPosition at, boolean withdrawal) {
        return world.visits.stream().filter(v -> v.at().equals(at) && v.withdrawal() == withdrawal)
                .map(Visit::offered).toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deliversOnlyEightFromTheSelectedRegionOrStorageArea(boolean category) {
        var excluded = category ? SAMPLE : OUTSIDE;
        world.chest(excluded, glass(64));
        world.chest(SOURCE, glass(8));
        save("{\"minecraft:glass\":10}", category ? "category-zone:" + ZONE.id() : REGION, Map.of());
        var result = run(TaskRunState.FAILED);
        reports(result, "已交 {minecraft:glass=8}", "未交 {minecraft:glass=2}");
        assertEquals(Map.of(GLASS, 8), stock(DELIVERY));
        assertEquals(Map.of(), stock(SOURCE));
        assertEquals(Map.of(GLASS, 64), stock(excluded));
        assertTrue(offers(excluded, true).isEmpty());
    }

    @Test void oldWaterRequestDeliversHealingPotionAndCreditsItOnRerun() {
        var healing = PotionContents.createItemStack(Items.POTION, Potions.HEALING);
        world.chest(SOURCE, healing);
        save("{\"minecraft:potion[water]\":1}", REGION, Map.of());
        var first = run(TaskRunState.SUCCEEDED);
        assertEquals(Map.of(MinecraftItemIdentity.key(healing), 1), stock(DELIVERY));
        var delivered = world.containers.get(DELIVERY).getItem(0);
        assertEquals(healing.get(DataComponents.POTION_CONTENTS), delivered.get(DataComponents.POTION_CONTENTS));
        assertEquals(Map.of(), stock(SOURCE));
        reports(first, "已交 {minecraft:potion=1}");
        assertAlreadyDelivered(first, "minecraft:potion=1");
    }

    private void assertAlreadyDelivered(TaskRunSnapshot first, String existing) {
        var visits = List.copyOf(world.visits);
        int reads = world.reads.size();
        var second = run(TaskRunState.SUCCEEDED);
        assertNotEquals(first.runId(), second.runId());
        assertEquals(List.of(DELIVERY), world.reads.subList(reads, world.reads.size()));
        assertEquals(visits, world.visits, "第二次盘点后应直接完成");
        reports(second, "盘点已有 {" + existing + "}", "本次已取 {}，已交 {}，未交 {}");
    }

    @Test void skipsNamedGlassButDeliversBothExactPickaxes() {
        var sample = named(glass(4), "样品");
        var pick = new ItemStack(Items.DIAMOND_PICKAXE);
        var namedPick = named(pick.copy(), "矿工");
        world.chest(SOURCE, sample, glass(2), namedPick, pick);
        save("{\"minecraft:glass\":3,\"minecraft:diamond_pickaxe\":2}", REGION, Map.of());
        reports(run(TaskRunState.FAILED), "未交 {minecraft:glass=1}");
        assertEquals(Map.of(MinecraftItemIdentity.key(sample), 4), stock(SOURCE));
        assertEquals(Map.of(GLASS, 2, "minecraft:diamond_pickaxe", 1, MinecraftItemIdentity.key(namedPick), 1),
                stock(DELIVERY));
    }

    @Test void oldCollectShulkersSettingStillFinishesWithoutStocktakeOrPickup() {
        world.chest(SOURCE, new ItemStack(Items.SHULKER_BOX));
        save("{\"minecraft:shulker_box\":1,\"minecraft:blue_shulker_box\":3}", null,
                Map.of("collectShulkerBoxes", "true"));
        reports(run(TaskRunState.SUCCEEDED), "无需收集", "未交 {}");
        assertTrue(world.reads.isEmpty() && world.visits.isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void packsGlassUsingOnlyANamedOrDyedEmptyBox(boolean dyed) {
        var empty = dyed ? new ItemStack(Items.DYED_SHULKER_BOX.blue()) : named(new ItemStack(Items.SHULKER_BOX), "周转");
        world.chest(SUPPLY, empty);
        world.chest(SOURCE, glass(8));
        glassTask(8, true);
        reports(run(TaskRunState.SUCCEEDED), "已交 {minecraft:glass=8}");
        assertBox(DELIVERY, empty, 8);
        assertEquals(Map.of(), stock(SUPPLY));
        assertEquals(List.of(Map.of(MinecraftItemIdentity.key(empty), 1)), offers(SUPPLY, true));
    }

    @Test void packsFromSharedSupplyRegionInIndependentMode() {
        var empty = new ItemStack(Items.SHULKER_BOX);
        world.chest(SUPPLY, empty);
        world.chest(SOURCE, glass(8));
        var policy = new TaskCleanupPolicy(null, TaskResumeMode.CONTINUE, List.of(), null,
                new dev.stowling.v2.model.EmptyBoxWarehousePolicy(true, "region:" + BOX_AREA.id(), false, 0));
        save("{\"minecraft:glass\":8}", REGION, Map.of("boxedDelivery", "true", "deliveryMode", "INDEPENDENT"),
                List.of(ZONE), CoordinateCatalog.EMPTY, policy);
        run(TaskRunState.SUCCEEDED);
        assertBox(DELIVERY, empty, 8);
        assertEquals(Map.of(), stock(SUPPLY));
        var history = manager.materialHistory().forTask(taskId);
        assertEquals(1, history.size());
        var entry = history.getFirst();
        assertEquals(Map.of(GLASS, 8), entry.delivered());
        assertEquals(Map.of(), entry.remaining());
        assertEquals(DELIVERY, entry.chests().getFirst().position());
        assertEquals(Map.of(GLASS, 8), entry.chests().getFirst().items());
    }

    private void assertBox(BlockPosition at, ItemStack shell, int glass) {
        var boxes = world.containers.get(at).getItems().stream().filter(s -> !s.isEmpty()).toList();
        assertEquals(1, boxes.size());
        var box = boxes.getFirst();
        assertEquals(1, box.getCount());
        assertTrue(MinecraftItemIdentity.sameBoxShell(shell, box));
        assertEquals(Map.of(GLASS, glass), MinecraftDroppedItemObserver.boxContents(box));
    }

    private ItemStack sourceBox() {
        var box = named(new ItemStack(Items.DYED_SHULKER_BOX.red()), "来源原盒");
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(glass(64))));
        world.chest(SOURCE, box);
        return box;
    }

    @Test void returnsOriginalBoxWith44AndDelivers20InADifferentBoxOnlyOnce() {
        var original = sourceBox();
        var deliveryBox = named(new ItemStack(Items.DYED_SHULKER_BOX.blue()), "交付盒");
        world.chest(SUPPLY, deliveryBox);
        glassTask(20, true);
        var first = run(TaskRunState.SUCCEEDED);
        assertBox(SOURCE, original, 44);
        assertBox(DELIVERY, deliveryBox, 20);
        assertTrue(world.backpack.isEmpty());
        assertAlreadyDelivered(first, "minecraft:glass=20");
        assertBox(SOURCE, original, 44);
    }

    @Test void failedPartialDeliveryOnlySendsTheConfirmedRemainderWithoutAnotherTask() {
        world.backpack.setItem(1, new ItemStack(Items.DIRT, 5));
        world.chest(SOURCE, glass(30));
        world.fault = new Fault(DELIVERY, false, 3, 0, false);
        save("{\"minecraft:glass\":10}", REGION, Map.of(), List.of(ZONE), CoordinateCatalog.EMPTY,
                new TaskCleanupPolicy("coordinate:" + TARGET.id(), TaskResumeMode.RESTART));
        var result = run(TaskRunState.FAILED);
        reports(result, "余货和临时盒已收尾", "收尾后累计交付 {minecraft:glass=10}");
        assertEquals(List.of(Map.of(GLASS, 10)), offers(SOURCE, true));
        assertEquals(List.of(Map.of(GLASS, 10), Map.of(GLASS, 7)), offers(DELIVERY, false));
        assertEquals(Map.of(GLASS, 10), stock(DELIVERY));
        assertEquals(Map.of("minecraft:dirt", 5), counts(world.backpack));
        assertEquals(Map.of(GLASS, 10), manager.materialHistory().forTask(taskId).getFirst().delivered());
    }

    @Test void fullChestIsRetriedWhenSpaceBecomesAvailableWhileIdle() {
        world.chest(SOURCE, glass(10));
        save("{\"minecraft:glass\":10}", REGION, Map.of(), List.of(ZONE), CoordinateCatalog.EMPTY,
                new TaskCleanupPolicy("coordinate:" + TARGET.id(), TaskResumeMode.RESTART));
        var id = service.runTask(taskId).runId();
        for (int i = 0; i < 60 && counts(world.backpack).isEmpty(); i++) manager.tick();
        assertEquals(Map.of(GLASS, 10), counts(world.backpack));
        var full = new ItemStack[27];
        java.util.Arrays.setAll(full, i -> new ItemStack(Items.DIRT, 64));
        world.chest(DELIVERY, full);
        for (int i = 0; i < 80 && manager.busy()
                && !manager.status().orElseThrow().message().contains("稍后重试"); i++) manager.tick();
        var pending = manager.status().orElseThrow();
        assertTrue(pending.message().contains("稍后重试"), pending::message);
        world.chest(DELIVERY);
        reports(finish(id, TaskRunState.FAILED), "余货和临时盒已收尾");
        assertEquals(List.of(Map.of(GLASS, 10)), offers(SOURCE, true));
        assertEquals(Map.of(GLASS, 10), stock(DELIVERY));
        assertTrue(manager.status().isEmpty());
    }

    @Test void cancelDuringDeliverySettlesInFlightReceiptAndDoesNotCollectAgain() {
        world.chest(SOURCE, glass(30));
        world.fault = new Fault(DELIVERY, false, 3, 0, true);
        glassTask(10, false);
        var runId = service.runTask(taskId).runId();
        for (int i = 0; i < 100 && !world.awaitingCancel; i++) manager.tick();
        assertTrue(world.awaitingCancel, () -> manager.runs().toString());
        service.cancelRun(runId);
        // An already submitted deposit can receive its server acknowledgement after cancellation.
        manager.tick();
        assertEquals(TaskRunState.INTERRUPTING, manager.status().orElseThrow().state());
        assertTrue(stock(DELIVERY).isEmpty());
        world.receiptReleased = true;
        var result = finish(runId, TaskRunState.CANCELLED);
        reports(result, "本次已取 {minecraft:glass=10}", "已交 {minecraft:glass=3}", "未交 {minecraft:glass=7}");
        assertEquals(Map.of(GLASS, 3), stock(DELIVERY));
        assertEquals(Map.of(GLASS, 7), counts(world.backpack));
        assertEquals(List.of(Map.of(GLASS, 10)), offers(SOURCE, true));
        assertEquals(List.of(Map.of(GLASS, 10)), offers(DELIVERY, false));
    }

    @Test void cancelAfterTakingGlassRecoversAndReturnsTheBorrowedBox() {
        var original = sourceBox();
        glassTask(20, false);
        var runId = service.runTask(taskId).runId();
        for (int i = 0; i < 100 && offers(SITE, true).isEmpty(); i++) manager.tick();
        assertEquals(List.of(Map.of(GLASS, 20)), offers(SITE, true));
        assertTrue(stock(SOURCE).isEmpty(), "取消时原盒仍在地上");
        service.cancelRun(runId);
        reports(finish(runId, TaskRunState.CANCELLED), "本次已取 {minecraft:glass=20}", "已交 {}");
        assertBox(SOURCE, original, 44);
        assertEquals(Map.of(GLASS, 20), counts(world.backpack));
        assertEquals(List.of(Map.of(GLASS, 20)), offers(SITE, true));
        assertEquals(List.of(Map.of(), Map.of(MinecraftItemIdentity.key(original), 1)), offers(SOURCE, true));
        assertTrue(offers(DELIVERY, false).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void uncertainWithdrawalOrDeliveryStopsAtTheFirstAffectedReceipt(boolean withdrawal) {
        world.chest(SOURCE, glass(30));
        world.fault = new Fault(withdrawal ? SOURCE : DELIVERY, withdrawal, 3, 2, false);
        glassTask(10, false);
        var result = run(TaskRunState.INTERRUPTION_FAILED);
        assertEquals(Map.of(GLASS, 2), result.storageToVerify());
        if (withdrawal) {
            reports(result, "待核实", "本次已取 {minecraft:glass=3}", "已交 {}");
        } else {
            reports(result, "待核实", "本次已取 {minecraft:glass=10}", "已交 {minecraft:glass=3}");
        }
        assertEquals(List.of(Map.of(GLASS, 10)), offers(SOURCE, true));
        assertEquals(withdrawal ? List.of() : List.of(Map.of(GLASS, 10)), offers(DELIVERY, false));
        assertEquals(withdrawal ? Map.of() : Map.of(GLASS, 3), stock(DELIVERY));
    }

    @Test void uncertainReturnNamesTheOriginalBoxAndRetainsConfirmedGlass() {
        var box = sourceBox();
        var returned = box.copy();
        returned.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(glass(44))));
        world.fault = new Fault(SOURCE, false, 0, 1, false);
        glassTask(20, false);
        var result = run(TaskRunState.INTERRUPTION_FAILED);
        assertEquals(Map.of(MinecraftItemIdentity.key(returned), 1), result.storageToVerify());
        reports(result, "归还原箱数量未确认", "本次已取 {minecraft:glass=20}", "已交 {}");
        assertEquals(List.of(Map.of(), Map.of(MinecraftItemIdentity.key(box), 1)), offers(SOURCE, true));
        assertEquals(List.of(Map.of(GLASS, 20)), offers(SITE, true));
        assertEquals(List.of(Map.of(MinecraftItemIdentity.key(returned), 1)), offers(SOURCE, false));
        assertTrue(offers(DELIVERY, false).isEmpty());
    }

    @Test void missingSourceReportsTheSelectionRequiredBeforeStocktake() {
        world.chest(DELIVERY, glass(10));
        save("{\"minecraft:glass\":10}", null, Map.of());
        reports(run(TaskRunState.FAILED), "请选择取货分类区或区域");
        assertTrue(world.reads.isEmpty() && world.visits.isEmpty());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void noSecondEmptyBoxPreservesTheFirstConfirmedBoxDelivery(boolean returnRemainder) {
        world.chest(SUPPLY, new ItemStack(Items.SHULKER_BOX));
        world.chest(SOURCE, glass(8), new ItemStack(Items.IRON_INGOT, 5));
        save("{\"minecraft:glass\":8,\"minecraft:iron_ingot\":5}", REGION,
                Map.of("boxedDelivery", "true", "singleMaterialBoxes", "true"), List.of(ZONE), CoordinateCatalog.EMPTY,
                new TaskCleanupPolicy(returnRemainder ? REGION : null, TaskResumeMode.RESTART,
                        List.of("coordinate:" + BOXES.id()), null));
        var result = run(returnRemainder ? TaskRunState.FAILED : TaskRunState.INTERRUPTION_FAILED);
        var packed = MinecraftDroppedItemObserver.boxContents(world.containers.get(DELIVERY).getItem(0));
        var remaining = returnRemainder ? stock(SOURCE) : counts(world.backpack);
        assertEquals(java.util.Set.of(Map.of(GLASS, 8), Map.of("minecraft:iron_ingot", 5)), java.util.Set.of(packed, remaining));
        reports(result, "缺少可用空盒", "已交 " + packed, "未交 " + remaining);
        if (returnRemainder) {
            var history = manager.materialHistory().forTask(taskId).getFirst();
            assertEquals(packed, history.delivered());
            assertEquals(remaining, history.remaining());
            assertTrue(world.backpack.isEmpty());
        } else assertTrue(stock(SOURCE).isEmpty());
        assertEquals(1, stock(DELIVERY).size());
        assertEquals(returnRemainder ? 1 : 0, offers(SOURCE, false).size());
        actions(1, returnRemainder ? 10 : 9, 2, 1);
    }

    @ParameterizedTest @ValueSource(strings = {"TOP_UP", "INDEPENDENT"})
    void oneFreeSlotForcesTwoBatchesAndTheSecondTakesOnlySix(String mode) {
        for (int i = 0; i < 35; i++) world.backpack.setItem(i, new ItemStack(Items.STONE, 64));
        world.chest(SOURCE, glass(64), glass(64));
        save("{\"minecraft:glass\":70}", REGION, Map.of("deliveryMode", mode));
        reports(run(TaskRunState.SUCCEEDED), "已交 {minecraft:glass=70}", "未交 {}");
        assertEquals(List.of(Map.of(GLASS, 64), Map.of(GLASS, 6)), offers(SOURCE, true));
        assertEquals(List.of(Map.of(GLASS, 64), Map.of(GLASS, 6)), offers(DELIVERY, false));
        assertEquals(Map.of(GLASS, 58), stock(SOURCE));
        assertEquals(Map.of(GLASS, 70), stock(DELIVERY));
        assertEquals(Map.of(GLASS, 70), manager.materialHistory().forTask(taskId).getFirst().delivered());
        assertEquals(List.of(DELIVERY, SOURCE, DELIVERY, SOURCE, DELIVERY), world.opens);
        actions(0, 5, 2, 2);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void deliversTheFullCargoBatchWithNineEmptyHotbarSlots(boolean boxed) {
        int batch = 27 * 64;
        var source = new net.minecraft.world.SimpleContainer(54);
        for (int slot = 0; slot < 27; slot++) source.setItem(slot, glass(64));
        source.setItem(27, glass(1));
        world.containers.put(SOURCE, source);
        world.containers.put(DELIVERY, new net.minecraft.world.SimpleContainer(54));
        world.chest(SUPPLY, new ItemStack(Items.SHULKER_BOX), new ItemStack(Items.SHULKER_BOX));
        glassTask(batch + 1, boxed);
        var runId = service.runTask(taskId).runId();
        for (int i = 0; i < 100 && offers(SOURCE, true).isEmpty(); i++) manager.tick();
        assertEquals(List.of(Map.of(GLASS, batch)), offers(SOURCE, true));
        for (int slot = 0; slot < 9; slot++) assertTrue(world.backpack.getItem(slot).isEmpty());
        if (boxed) {
            for (int i = 0; i < 100 && offers(SUPPLY, true).isEmpty(); i++) manager.tick();
            assertTrue(MinecraftItemIdentity.isBox(world.backpack.getItem(0)));
            assertEquals(1, offers(SOURCE, true).size());
        }
        reports(finish(runId, TaskRunState.SUCCEEDED), "已交 {minecraft:glass=1729}");
        assertEquals(List.of(Map.of(GLASS, batch), Map.of(GLASS, 1)), offers(SOURCE, true));
        assertTrue(offers(SUPPLY, false).isEmpty());
        if (boxed) {
            assertEquals(List.of(Map.of(GLASS, batch), Map.of(GLASS, 1)), offers(SITE, false));
        } else {
            assertEquals(List.of(Map.of(GLASS, batch), Map.of(GLASS, 1)), offers(DELIVERY, false));
        }
    }

    @Test void reservesShellSpaceBeforeLoadingWithAnOccupiedHotbar() {
        for (int i = 0; i < 9; i++) world.backpack.setItem(i, new ItemStack(Items.DIRT, 64));
        var source = new net.minecraft.world.SimpleContainer(27);
        for (int i = 0; i < 27; i++) source.setItem(i, glass(64));
        world.containers.put(SOURCE, source);
        world.chest(SUPPLY, new ItemStack(Items.SHULKER_BOX), new ItemStack(Items.SHULKER_BOX));
        glassTask(27 * 64, true);
        run(TaskRunState.SUCCEEDED);
        assertEquals(List.of(SUPPLY, SOURCE, SITE, DELIVERY, SUPPLY, SOURCE, SITE, DELIVERY),
                world.visits.stream().map(Visit::at).toList());
        assertEquals(List.of(Map.of(GLASS, 26 * 64), Map.of(GLASS, 64)), offers(SOURCE, true));
        assertTrue(offers(SUPPLY, false).isEmpty());
        assertEquals(2, world.placements);
        assertEquals(2, world.recoveries);
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void startsDeliveryBeforeFetchingTheNextMaterialWhenCargoIsFull(boolean boxed) {
        int batch = 27 * 64;
        var source = new net.minecraft.world.SimpleContainer(54);
        for (int slot = 0; slot < 27; slot++) {
            source.setItem(slot, glass(64));
            source.setItem(27 + slot, new ItemStack(Items.STONE, 64));
        }
        world.containers.put(SOURCE, source);
        world.containers.put(DELIVERY, new net.minecraft.world.SimpleContainer(54));
        world.chest(SUPPLY, new ItemStack(Items.SHULKER_BOX), new ItemStack(Items.SHULKER_BOX));
        save("{\"minecraft:glass\":1728,\"minecraft:stone\":1728}", REGION,
                Map.of("boxedDelivery", Boolean.toString(boxed)));
        run(TaskRunState.SUCCEEDED);
        var takes = offers(SOURCE, true);
        assertEquals(2, takes.size());
        assertEquals(java.util.Set.of(Map.of(GLASS, batch), Map.of("minecraft:stone", batch)), java.util.Set.copyOf(takes));
        var first = world.visits.indexOf(new Visit(SOURCE, true, takes.getFirst()));
        assertEquals(boxed ? SUPPLY : DELIVERY, world.visits.get(first + 1).at());
        assertEquals(takes, offers(boxed ? SITE : DELIVERY, false));
        assertEquals(2, offers(DELIVERY, false).size());
        assertEquals(boxed ? 2 : 0, world.placements);
        assertEquals(world.placements, world.recoveries);
        assertEquals(boxed ? 2 : 0, offers(SUPPLY, true).size());
        assertTrue(offers(SUPPLY, false).isEmpty());
    }
}
