package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.client.automation.MinecraftShulkerAction.RecoveryAccess;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MinecraftShulkerSiteRecoveryTest {
    private static final BlockPos PLAYER_FEET = new BlockPos(0, 64, 0);
    private static final BlockPosition DIAGONAL = new BlockPosition(-1, 64, -1);
    private static final BlockPosition CARDINAL = new BlockPosition(1, 64, 0);
    private static final BlockPosition DISTANT = new BlockPosition(-3, 64, 0);

    @BeforeAll
    static void initializeRegistries() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void availabilityScansTheSameSiteAgainWithoutReservingItAndDistinguishesMissingStands() {
        var region = List.of(new BlockPos(CARDINAL.x(), CARDINAL.y(), CARDINAL.z()));
        var c = placement("world");
        var stand = CARDINAL.offset(0, 0, 1);
        var blocked = new java.util.HashSet<BlockPosition>();
        var rejected = new java.util.HashSet<MinecraftShulkerSites.Candidate>();
        java.util.function.Supplier<MinecraftShulkerSites.Selection> scan = () -> MinecraftShulkerSites.selectRange(
                region, site -> !blocked.contains(site), site -> MinecraftShulkerSites.candidates(site, c,
                        () -> { throw new AssertionError("request requires a recovery stand"); },
                        cell -> stand.equals(cell) && !blocked.contains(cell)),
                rejected, java.util.Comparator.comparingInt(pair -> pair.site().x()));
        var candidate = new MinecraftShulkerSites.Candidate(CARDINAL, stand);
        assertEquals(candidate, scan.get().candidate());
        assertEquals(new SiteCheckResult(Availability.AVAILABLE, null), scan.get().availability());
        assertTrue(rejected.isEmpty());
        blocked.add(stand);
        assertEquals(new SiteCheckResult(Availability.UNAVAILABLE, PlacementFailure.NO_REACHABLE_STAND),
                scan.get().availability());
        blocked.add(CARDINAL);
        assertEquals(new SiteCheckResult(Availability.UNAVAILABLE, PlacementFailure.NO_VALID_SITE),
                scan.get().availability());
    }

    @Test
    void ownerCanHoldMultipleBoxesAndSiteChecksProtectOnlyCellsInTheRequestedDimension() {
        var registry = new MinecraftShulkerOperations.Control(null);
        UUID inline = UUID.randomUUID(), parent = UUID.randomUUID();
        var constraints = placement("world");
        var first = new MinecraftShulkerAction.Resource(CARDINAL, new ItemStack(Items.SHULKER_BOX));
        var stand = CARDINAL.offset(0, 0, 1);
        first.verifiedStand = PackingStandSearch.bounds(stand, 0, 0);
        var a = registry.register(inline, constraints, first);
        var b = registry.register(inline, constraints,
                new MinecraftShulkerAction.Resource(DISTANT, new ItemStack(Items.SHULKER_BOX)));
        var other = registry.register(parent, placement("other"),
                new MinecraftShulkerAction.Resource(DIAGONAL, new ItemStack(Items.SHULKER_BOX)));
        var occupied = Set.of(CARDINAL, CARDINAL.offset(0, 1, 0), stand, DISTANT, DISTANT.offset(0, 1, 0));
        assertEquals(occupied, registry.occupied("world"));
        assertEquals(Set.of(DIAGONAL, DIAGONAL.offset(0, 1, 0)), registry.occupied("other"));
        var excluded = MinecraftShulkerSites.exclusions(constraints, registry.occupied("world"));
        assertTrue(excluded.containsAll(occupied));
        assertTrue(excluded.containsAll(constraints.reservedStandPositions()));
        assertTrue(excluded.containsAll(constraints.forbiddenPositions()));
        assertEquals(List.of(a, b), registry.handles(inline));
        first.receipt.begin(java.util.Map.of(), Set.of(), Set.of());
        registry.transfer(inline, parent);
        var handles = registry.takeOver(parent).toCompletableFuture().join();
        assertEquals(List.of(a.handleId(), b.handleId(), other.handleId()),
                handles.stream().map(ShulkerHandle::handleId).toList());
        assertTrue(handles.getFirst().recoveryBegun());
        assertTrue(handles.stream().allMatch(h -> h.owner().equals(parent)));
        registry.release(inline, Set.of(parent));
        assertTrue(registry.handles(parent).isEmpty());
    }

    private static PlacementConstraints placement(String dimension) {
        return new PlacementConstraints(dimension, CARDINAL, SiteSearchScope.BASELINE, null,
                new FallbackPolicy(List.of()), SiteScoreOrder.NEAREST_ANCHOR, true, true, false, true,
                false, Set.of(DIAGONAL.offset(0, 0, 3)), Set.of(DIAGONAL.offset(0, 0, 4)));
    }

    @Test
    void defaultTasksRequireAnAdjacentStandEvenWhenPlacementIsInReach() {
        var c = MinecraftStorageAutomation.constraints(new dev.stowling.v2.runtime.modules.TaskRunWorkspace().shulkerPolicy(),
                "world", new dev.stowling.automation.ContainerTarget(DISTANT, "chest"), null, DIAGONAL, Set.of(), Set.of());
        assertEquals(List.of(DIAGONAL), c.fallbackPolicy().positions());
        assertTrue(c.standBeforePlace());
        assertTrue(c.requireSameLevelRecoveryStand());
        assertTrue(c.reselectOnPreClickInvalid());
        assertTrue(MinecraftShulkerSites.candidates(DISTANT, c, () -> true, stand -> false).isEmpty());
        var pairs = MinecraftShulkerSites.candidates(DISTANT, c, () -> true, stand -> true);
        assertEquals(Set.of(DISTANT.offset(1, 0, 0), DISTANT.offset(-1, 0, 0),
                        DISTANT.offset(0, 0, 1), DISTANT.offset(0, 0, -1)),
                Set.copyOf(pairs.stream().map(MinecraftShulkerSites.Candidate::stand).toList()));
        var region = List.of(new BlockPos(DISTANT.x(), DISTANT.y(), DISTANT.z()));
        var next = MinecraftShulkerSites.selectRange(region, site -> true, site -> pairs,
                Set.of(pairs.getFirst()), java.util.Comparator.comparingInt(pair -> pair.site().x()));
        assertEquals(pairs.get(1), next.candidate());
        var exhausted = MinecraftShulkerSites.selectRange(region, site -> true, site -> pairs,
                Set.copyOf(pairs), java.util.Comparator.comparingInt(pair -> pair.site().x()));
        assertEquals(PlacementFailure.NO_REACHABLE_STAND, exhausted.failure());
    }

    @Test
    void classificationAlwaysApproachesRegardlessOfLegacySetting() {
        var workspace = new dev.stowling.v2.runtime.modules.TaskRunWorkspace();
        var target = new dev.stowling.automation.ContainerTarget(DISTANT, "chest");
        var area = PackingStandSearch.bounds(DISTANT, 1, 0);
        for (boolean approach : List.of(false, true)) {
            workspace.configureClassificationTask(true, approach);
            var c = MinecraftStorageAutomation.constraints(workspace.shulkerPolicy(), "world", target, area, CARDINAL, Set.of(), Set.of());
            assertEquals(SiteSearchScope.SPECIFIED_AREA, c.siteSearchScope());
            assertEquals(approach ? List.of() : List.of(CARDINAL), c.fallbackPolicy().positions());
            assertTrue(c.requireSameLevelRecoveryStand());
            assertTrue(c.avoidEntities());
            assertTrue(c.avoidDroppedItems());
            assertTrue(c.standBeforePlace());
            assertTrue(c.reselectOnPreClickInvalid());
            assertTrue(MinecraftShulkerSites.candidates(DISTANT, c, () -> true, DISTANT.offset(1, 0, 1)::equals).isEmpty());
            var stand = DISTANT.offset(1, 0, 0);
            assertEquals(List.of(new MinecraftShulkerSites.Candidate(DISTANT, stand)),
                    MinecraftShulkerSites.candidates(DISTANT, c, () -> false, stand::equals));
            var unrestricted = MinecraftStorageAutomation.constraints(workspace.shulkerPolicy(), "world", target, null, CARDINAL, Set.of(), Set.of());
            assertEquals(approach ? SiteSearchScope.LAYERED : SiteSearchScope.BASELINE, unrestricted.siteSearchScope());
            assertEquals(List.of(CARDINAL), unrestricted.fallbackPolicy().positions());
        }
    }

    @Test
    void actualSupportHeightBodyClearanceAndPickupRangeDetermineStandability() {
        var site = new BlockPosition(1, 0, 0);
        var stand = new BlockPosition(0, 0, 0);
        for (double top : List.of(-0.9375, -0.5, 0.0, 0.0625, 0.125)) {
            var support = Shapes.box(0, -1, 0, 1, top, 1);
            assertTrue(canStand(site, stand, List.of(support), List.of()));
        }
        assertFalse(canStand(site, stand, List.of(), List.of()));
        assertFalse(canStand(site, stand, List.of(Shapes.box(0, -1, 0, 1, -0.95, 1)), List.of()));
        assertFalse(canStand(site, stand, List.of(Shapes.box(0, -1, 0, 0.1, 0, 1)), List.of()));
        var slab = Shapes.box(0, -1, 0, 1, -0.5, 1);
        assertFalse(canStand(site, stand, List.of(slab, Shapes.box(0, 1, 0, 1, 2, 1)), List.of()));
        assertFalse(canStand(site, stand, List.of(slab), List.of(new AABB(1, 0, 1, 1.25, 0.25, 1.25))));
    }

    private static boolean canStand(BlockPosition site, BlockPosition stand,
            List<VoxelShape> collisions, List<AABB> hazards) {
        var body = new AABB(stand.x() + 0.2, stand.y(), stand.z() + 0.2,
                stand.x() + 0.8, stand.y() + 1.8, stand.z() + 0.8);
        return MinecraftShulkerAction.canStandForRecovery(MinecraftShulkerAction.miningArea(site), body,
                collisions, standing -> collisions.stream().noneMatch(shape ->
                        Shapes.joinIsNotEmpty(shape, Shapes.create(standing), BooleanOp.AND)), hazards);
    }
}
