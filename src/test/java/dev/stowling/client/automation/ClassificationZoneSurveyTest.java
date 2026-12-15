package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.model.*;
import dev.stowling.v2.scan.CategoryScanDefinition;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ClassificationZoneSurveyTest {
    private static final AreaBounds MARKERS = new AreaBounds(0, 64, 0, 5, 64, 0);
    private static final AreaBounds STORAGE = new AreaBounds(0, 64, 2, 5, 64, 2);
    private static final AreaBounds OVERALL = new AreaBounds(0, 64, 0, 5, 64, 2);
    private static final String DIMENSION = "minecraft:the_nether";

    @BeforeAll
    static void initialize() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void missingChunkAbortsEvenWhenTheFailedAreaWouldHaveNoSamples() {
        var binding = new CategoryBindingDefinition(UUID.randomUUID(), MARKERS, STORAGE,
                ContainerContentsCategoryRule.ID);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Samples", List.of(binding));
        var error = assertThrows(IllegalStateException.class, () -> new ClassificationZoneSurvey(
                (dimension, area, types) -> CompletableFuture.completedFuture(area.equals(STORAGE)
                        ? WorldScanResult.failure("缺少区块 (1, 2)") : new WorldScanResult("", List.of(), List.of())),
                zone, DIMENSION, -64, 319));
        assertEquals("缺少区块 (1, 2)", error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void eitherHalfReplacesTheWholeChestAndEachSampleUsesItsOwnStand(int overrideX) {
        var rule = new CategoryContainerOverrideDefinition(UUID.randomUUID(), new BlockPosition(overrideX, 64, 2),
                CategoryContainerOverrideMode.REPLACE, List.of("minecraft:gold_ingot"));
        var binding = binding(List.of(rule));
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Samples", List.of(binding), null, null, OVERALL);
        var result = new WorldScanResult("", List.of(chest(0, 0, null), chest(5, 0, null),
                chest(1, 2, new BlockPos(0, 64, 2)), chest(5, 2, null)), List.of());
        var survey = new ClassificationZoneSurvey((dimension, area, types) -> CompletableFuture.completedFuture(result),
                zone, DIMENSION, -64, 319);
        var samples = survey.samples();
        assertEquals(2, samples.size());
        assertThrows(IllegalStateException.class, survey::resolve);
        assertEquals(binding.standingPlan().points().stream().map(CategoryStandingPoint::feetArea).toList(),
                samples.stream().map(box -> box.standingArea()).toList());
        survey.recordSample(samples.getFirst(), List.of("minecraft:stone"));
        survey.recordSample(samples.getLast(), List.of("minecraft:glass"));
        var categories = survey.resolve().categories();
        assertEquals(java.util.Set.of("minecraft:gold_ingot", "minecraft:glass"), categories.keySet());
        var doubleChest = categories.get("minecraft:gold_ingot").getFirst();
        assertEquals(new BlockPosition(0, 64, 2), doubleChest.physicalPosition());
        assertTrue(doubleChest.classificationStanding());
        assertEquals(samples.getFirst().standingArea(), doubleChest.standingArea());
        assertEquals(samples.getLast().standingArea(), categories.get("minecraft:glass").getFirst().standingArea());
    }

    @Test
    void dedicatedZoneScansItsSavedDimensionAndKeepsTheTwoStandingSubregions() {
        var binding = binding(List.of());
        var total = new AreaBounds(0, 64, 0, 5, 64, 5);
        var scan = new CategoryScanDefinition(total, DIMENSION, "Z", 3, 0, 2,
                List.of(binding), List.of(), List.of());
        var options = new Gson().fromJson("{\"recognitionMode\":\"unstackable\"}", CategoryZoneOptions.class);
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Equipment", List.of(binding), null, options,
                total, scan);
        var observed = new WorldScanResult("", List.of(chest(0, 2, null), chest(5, 2, null)),
                List.of(frame(0, "minecraft:diamond_helmet"), frame(5, "minecraft:minecart")));
        var survey = new ClassificationZoneSurvey((dimension, area, types) -> {
            assertEquals(DIMENSION, dimension);
            return CompletableFuture.completedFuture(area.equals(total) ? observed
                    : new WorldScanResult("", List.of(), List.of()));
        }, zone, "minecraft:overworld", -64, 319);
        assertTrue(survey.samples().isEmpty());
        var categories = survey.resolve().categories();
        var points = binding.standingPlan().points();
        assertEquals(points.getFirst().feetArea(), categories.get(
                UnstackableCategoryRule.familyCategory("minecraft:diamond_helmet")).getFirst().standingArea());
        assertEquals(points.getLast().feetArea(), categories.get(
                UnstackableCategoryRule.familyCategory("minecraft:minecart")).getFirst().standingArea());
    }

    @Test
    void actualSurveyHonorsOnlyTheSelectedSupportEvenWithoutAFrameAndStopsOnUnloadedChunks() {
        var id = UUID.randomUUID();
        var area = new AreaBounds(0, 64, 0, 2, 64, 2);
        var options = new CategoryZoneOptions("selection", "marker", "bulk", "inside-box", "",
                true, "minecraft:quartz_block");
        var template = new CategoryBindingDefinition(id, new AreaBounds(0, 64, 0, 0, 64, 1),
                new AreaBounds(0, 64, 2, 0, 64, 2), "DIRECT_BLOCK_ID", options.ignoredBlockIds(), List.of());
        var slices = List.of(0, 1, 2).stream().map(x -> new dev.stowling.v2.scan.CategoryScanSlice(x,
                new BlockPosition(x, 64, 0), "")).toList();
        var block = new dev.stowling.v2.scan.CategoryScanBlock(new BlockPosition(0, 64, 2),
                "minecraft:chest", "single", "north", null, 0, false);
        var scan = new CategoryScanDefinition(area, DIMENSION, "X", 1, 0, 3, List.of(template),
                List.of(block), slices, null, Map.of(id, List.of(new BlockPosition(0, 64, 1))),
                Map.of(id, new BlockPosition(0, 64, 0)), List.of());
        var hits = new java.util.ArrayList<WorldScanResult.BlockHit>();
        for (int x = 0; x < 3; x++) {
            hits.add(chest(x, 2, null));
            hits.add(new WorldScanResult.BlockHit("minecraft:quartz_block", new BlockPos(x, 64, 1),
                    Blocks.QUARTZ_BLOCK.defaultBlockState(), null, Map.of()));
        }
        var world = new WorldScanResult("", hits, List.of(frame(0, "minecraft:iron_ingot"),
                frame(1, "minecraft:iron_ingot")));
        for (int x : List.of(1, 2)) {
            var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Supports",
                    dev.stowling.v2.scan.CategoryScanEngine.savedBindings(scan), null, options, area, scan,
                    List.of(new SupportBlockAssignment("minecraft:quartz_block", DIMENSION, new BlockPosition(x, 64, 1))));
            var survey = new ClassificationZoneSurvey((dimension, bounds, types) ->
                    CompletableFuture.completedFuture(world), zone, DIMENSION, -64, 319);
            assertTrue(survey.samples().isEmpty());
            var categories = survey.resolve().categories();
            assertEquals(2, categories.get("minecraft:iron_ingot").size());
            assertEquals(List.of(new BlockPosition(x, 64, 2)), categories.get("minecraft:quartz_block")
                    .stream().map(dev.stowling.automation.ContainerTarget::position).toList());
            var error = assertThrows(IllegalStateException.class, () -> new ClassificationZoneSurvey(
                    (dimension, bounds, types) -> CompletableFuture.completedFuture(WorldScanResult.failure("区块未加载")),
                    zone, DIMENSION, -64, 319));
            assertTrue(error.getMessage().contains("未加载"));
        }
    }

    private static CategoryBindingDefinition binding(List<CategoryContainerOverrideDefinition> overrides) {
        var points = List.of(0, 5).stream().map(x -> new CategoryStandingPoint(new CategoryPositionDraft(x, 63, 1),
                new AreaBounds(x, 64, 0, x, 64, 0), new AreaBounds(x, 64, 2, x, 64, 2),
                false)).toList();
        return new CategoryBindingDefinition(UUID.randomUUID(), MARKERS, STORAGE, ContainerContentsCategoryRule.ID,
                List.of(), overrides, null, StoragePolicy.DEFAULT, true, "", false, null,
                new CategoryStandingPlan(true, points));
    }

    private static WorldScanResult.EntityHit frame(int x, String item) {
        var cell = new BlockPos(x, 64, 0);
        return new WorldScanResult.EntityHit("minecraft:glow_item_frame", UUID.randomUUID(), Vec3.atCenterOf(cell),
                cell, Direction.NORTH, cell.south(), new WorldScanResult.Item(item, 1));
    }

    private static WorldScanResult.BlockHit chest(int x, int z, BlockPos partner) {
        return new WorldScanResult.BlockHit("minecraft:chest", new BlockPos(x, 64, z),
                Blocks.CHEST.defaultBlockState(), partner, Map.of());
    }
}
