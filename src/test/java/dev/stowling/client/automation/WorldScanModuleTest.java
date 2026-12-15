package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.CommonLevelAccessor;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WorldScanModuleTest {
    private final Map<BlockPos, BlockState> blocks = new HashMap<>();
    private final List<String> reads = new ArrayList<>();
    private final Set<Integer> loadedX = Set.of(-1, 0);

    @Test
    void emptyScanAndMissingChunkHaveDifferentDiagnostics() {
        var log = new dev.stowling.v2.runtime.TaskDiagnosticLog();
        var bounds = ScanBounds.around(new BlockPosition(1, 64, 1), 1);
        var targets = new WorldScanModule.Targets(Set.of("minecraft:chest"), Set.of(), false);
        dev.stowling.v2.runtime.TaskTrace.within(log, java.util.UUID.randomUUID(), "TASK", "1", "SCAN", () -> {
            WorldScanModule.recordScan("overworld", bounds, targets, new WorldScanResult("", List.of(), List.of()));
            WorldScanModule.recordScan("overworld", bounds, targets, WorldScanResult.failure("区块未加载 1,2"));
            return null;
        });
        var events = log.read(0, 10).events();
        assertTrue(events.getFirst().details().contains("匹配方块=0"));
        assertEquals("CAUSE", events.getLast().kind());
        assertTrue(events.getLast().details().contains("区块未加载 1,2"));
    }

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    private CommonLevelAccessor world() {
        return (CommonLevelAccessor) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CommonLevelAccessor.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getMinY": {
                            return -64;
                        }
                        case "getMaxY": {
                            return 319;
                        }
                        case "getBlockState": {
                            reads.add("block");
                            return blocks.getOrDefault(args[0], Blocks.AIR.defaultBlockState());
                        }
                        case "getEntities": {
                            reads.add("entities");
                            return List.of();
                        }
                        default: {
                            throw new AssertionError("Unexpected world access: " + method.getName());
                        }
                    }
                });
    }

    private WorldScanResult scan(AreaBounds area, Set<String> blockTypes, Set<String> entityTypes,
            boolean allNonAir) {
        return WorldScanModule.observe(world(), ScanBounds.region(area),
                new WorldScanModule.Targets(blockTypes, entityTypes, allNonAir),
                (x, z) -> loadedX.contains(x));
    }

    @Test
    void mixedSelectionReadsBothKindsAndIncludesBothCorners() {
        var a = new BlockPos(-1, 50, 2);
        var b = new BlockPos(1, 50, 2);
        blocks.put(a, Blocks.STONE.defaultBlockState());
        blocks.put(b, Blocks.BARREL.defaultBlockState());
        var area = new AreaBounds(1, 50, 2, -1, 50, 2);
        var result = scan(area, Set.of(), Set.of("minecraft:item_frame"), true);
        assertTrue(result.succeeded());
        assertEquals(List.of(a, b), result.blocks().stream()
                .map(WorldScanResult.BlockHit::position).toList());
        assertEquals(List.of("block", "block", "block", "entities"), reads);
        assertEquals(List.of("minecraft:barrel"), scan(area, Set.of("barrel"), Set.of(), false)
                .blocks().stream().map(WorldScanResult.BlockHit::type).toList());
    }

    @Test
    void absentEntityIsAnEmptySuccessWithoutReadingBlocks() {
        var result = scan(new AreaBounds(1, 60, 1, 1, 60, 1),
                Set.of(), Set.of("minecraft:item"), false);
        assertTrue(result.succeeded());
        assertTrue(result.blocks().isEmpty());
        assertTrue(result.entities().isEmpty());
        assertEquals(List.of("entities"), reads);
    }

    @Test
    void largeRadiusScansOnlyEntitiesAfterCheckingTheWholeArea() {
        var scope = ScanBounds.around(new BlockPosition(-1, 80, 15), 64);
        var targets = new WorldScanModule.Targets(Set.of(), Set.of("minecraft:item"), false);
        var result = WorldScanModule.observe(world(), scope, targets, (x, z) -> true);
        assertTrue(result.succeeded());
        assertEquals(List.of("entities"), reads);

        reads.clear();
        var error = assertThrows(IllegalArgumentException.class, () ->
                WorldScanModule.observe(world(), scope, targets, (x, z) -> x != 3 || z != 4));
        assertTrue(error.getMessage().contains("尚未加载（3, 4）"));
        assertTrue(reads.isEmpty());
    }

    @Test
    void entityChunkLimitAppliesOnlyAboveTheCellLimit() {
        var targets = new WorldScanModule.Targets(Set.of(), Set.of("minecraft:item_frame"), false);
        // One chunk deep and 128 chunks wide, at exactly the original volume limit.
        var thin = ScanBounds.region(new AreaBounds(0, 0, 0, 2047, 127, 0));
        assertTrue(WorldScanModule.observe(world(), thin, targets, (x, z) -> true).succeeded());
        reads.clear();
        var large = ScanBounds.region(new AreaBounds(0, 0, 0, 1311, 255, 0));
        var error = assertThrows(IllegalArgumentException.class, () ->
                WorldScanModule.observe(world(), large, targets, (x, z) -> true));
        assertTrue(error.getMessage().contains("本次覆盖 82 个"));
        assertTrue(reads.isEmpty());
    }

    @Test
    void blockAndMixedScansKeepTheCellLimit() {
        var scope = ScanBounds.around(new BlockPosition(0, 80, 0), 32);
        for (var targets : List.of(
                new WorldScanModule.Targets(Set.of("minecraft:chest"), Set.of(), false),
                new WorldScanModule.Targets(Set.of(), Set.of("minecraft:item"), true))) {
            var error = assertThrows(IllegalArgumentException.class, () ->
                    WorldScanModule.observe(world(), scope, targets, (x, z) -> true));
            assertTrue(error.getMessage().contains("262144 格上限"));
        }
        assertTrue(reads.isEmpty());
    }

    @Test
    void checksAllChunksEvenForEntitiesBeforeReadingAnyHits() {
        var area = new AreaBounds(-1, 60, 0, 16, 60, 0);
        var error = assertThrows(IllegalArgumentException.class,
                () -> scan(area, Set.of(), Set.of("minecraft:item"), false));
        assertTrue(error.getMessage().contains("尚未加载（1, 0）"));
        assertTrue(reads.isEmpty());
    }

    @Test
    void rejectsUnknownTypesAndExcessiveRegionsBeforeReading() {
        var area = new AreaBounds(0, 60, 0, 0, 60, 0);
        var error = assertThrows(IllegalArgumentException.class,
                () -> scan(area, Set.of("missing:no_block"), Set.of(), false));
        assertTrue(error.getMessage().contains("missing:no_block"));
        var huge = new AreaBounds(-20_000_000, -64, -20_000_000, 20_000_000, 319, 20_000_000);
        assertThrows(IllegalArgumentException.class,
                () -> scan(huge, Set.of("stone"), Set.of(), false));
        assertTrue(reads.isEmpty());
    }

    @Test
    void radiusIsACubeCenteredOnTheBlockAndZeroSelectsOneCell() {
        var center = new BlockPosition(1, 60, -2);
        var scope = ScanBounds.around(center, 2);
        assertEquals(new AreaBounds(-1, 58, -4, 3, 62, 0), scope.cells());
        assertTrue(scope.entities().contains(-0.5, 58.5, -3.5));
        assertFalse(scope.entities().contains(3.5, 60.5, -1.5));
        assertTrue(ScanBounds.around(center, 0).entities().contains(1.99, 60.25, -1.2));
        assertThrows(IllegalArgumentException.class, () -> ScanBounds.around(center, -1));
    }

    @Test
    void doubleChestCountsOnceAndPartnerOutsideIsReportedWithoutReadingIt() {
        var first = new BlockPos(4, 60, 3);
        var left = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.TYPE, ChestType.LEFT);
        var other = ChestBlock.getConnectedBlockPos(first, left);
        blocks.put(first, left);
        blocks.put(other, left.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        var both = new AreaBounds(first.getX(), 60, first.getZ(), other.getX(), 60, other.getZ());
        var result = scan(both, Set.of("chest"), Set.of(), false);
        assertEquals(1, result.blocks().size());
        var chest = result.blocks().getFirst();
        assertEquals(Set.of(first, other), Set.of(chest.position(), chest.partner()));
        reads.clear();
        var half = scan(new AreaBounds(4, 60, 3, 4, 60, 3),
                Set.of("chest"), Set.of(), false).blocks().getFirst();
        assertEquals(first, half.position());
        assertEquals(other, half.partner());
        assertEquals(List.of("block"), reads);
    }
}
