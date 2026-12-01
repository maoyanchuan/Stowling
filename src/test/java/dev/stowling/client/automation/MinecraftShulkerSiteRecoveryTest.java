package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.client.automation.MinecraftStorageAutomation.RecoveryAccess;
import dev.stowling.domain.BlockPosition;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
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
    void nonClassificationTasksUseDistanceAndFallbackWithoutInspectingRecoverySpace() {
        Function<BlockPosition, RecoveryAccess> noChecks = site -> {
            throw new AssertionError("Non-classification task inspected recovery space at " + site);
        };
        assertEquals(DISTANT, select(List.of(CARDINAL, DISTANT, DIAGONAL), null, false, noChecks));
        assertEquals(DIAGONAL, select(List.of(), DIAGONAL, false, noChecks));
        assertEquals("原选址错误", assertThrows(IllegalStateException.class,
                () -> select(List.of(), null, false, noChecks)).getMessage());
    }

    @Test
    void diagonalOnlyOpeningIsBlockedEvenWhenThePlayerIsSettledThere() {
        var onlyOpening = DIAGONAL.offset(1, 0, 1);
        for (boolean settled : List.of(false, true)) {
            assertEquals(RecoveryAccess.BLOCKED, MinecraftShulkerAction.recoveryAccess(
                    DIAGONAL, PLAYER_FEET, settled, settled, onlyOpening::equals));
        }
        assertEquals(CARDINAL, select(List.of(DIAGONAL), CARDINAL, true, site ->
                MinecraftShulkerAction.recoveryAccess(site, PLAYER_FEET, true, true, onlyOpening::equals)));
    }

    @Test
    void anySingleCardinalOpeningWithThinSupportIsOpen() {
        for (var stand : List.of(DISTANT.offset(1, 0, 0), DISTANT.offset(-1, 0, 0),
                DISTANT.offset(0, 0, 1), DISTANT.offset(0, 0, -1))) {
            var support = Shapes.box(stand.x(), stand.y() - 1, stand.z(),
                    stand.x() + 1, stand.y() - 15.0 / 16.0, stand.z() + 1);
            assertEquals(RecoveryAccess.OPEN, MinecraftShulkerAction.recoveryAccess(
                    DISTANT, PLAYER_FEET, false, false, candidate ->
                            canStand(DISTANT, candidate, List.of(support), List.of())));
        }
    }

    @Test
    void standaloneClassificationPrefersCurrentCardinalStandOverSitesWithBetterDistanceScores() {
        var openStands = List.of(DIAGONAL.offset(0, 0, -1), DISTANT.offset(-1, 0, 0));
        Function<BlockPosition, RecoveryAccess> access = site -> {
            boolean settled = !site.equals(DISTANT);
            return MinecraftShulkerAction.recoveryAccess(site, PLAYER_FEET, settled, settled, openStands::contains);
        };
        assertEquals(RecoveryAccess.OPEN, access.apply(DIAGONAL));
        assertEquals(RecoveryAccess.OPEN, access.apply(DISTANT));
        assertEquals(RecoveryAccess.FROM_HERE, access.apply(CARDINAL));
        assertEquals(CARDINAL, select(List.of(DISTANT, DIAGONAL, CARDINAL), null, true, access));
        assertEquals(DISTANT, select(List.of(DIAGONAL, DISTANT), CARDINAL, true, access));
        assertEquals(RecoveryAccess.OPEN, MinecraftShulkerAction.recoveryAccess(
                CARDINAL, PLAYER_FEET, true, false, openStands::contains));
        assertEquals(RecoveryAccess.BLOCKED, MinecraftShulkerAction.recoveryAccess(
                CARDINAL, PLAYER_FEET, false, false, openStands::contains));
    }

    @Test
    void standaloneClassificationRejectsCandidatesAndFallbackWithOnlyDiagonalOpenings() {
        var fallback = new BlockPosition(1, 64, 1);
        var onlyOpening = new BlockPosition(0, 64, 0);
        var error = assertThrows(IllegalStateException.class,
                () -> select(List.of(DIAGONAL), fallback, true, site -> MinecraftShulkerAction.recoveryAccess(
                        site, PLAYER_FEET, true, true, onlyOpening::equals)));
        assertEquals("原选址错误。放盒点东南西北四面同层至少需要一个可站立的回收空间", error.getMessage());
    }

    private static BlockPosition select(List<BlockPosition> sites, BlockPosition fallback,
            boolean classificationTask, Function<BlockPosition, RecoveryAccess> access) {
        return MinecraftStorageAutomation.selectPackingSite(sites, () -> Optional.ofNullable(fallback),
                classificationTask, access, site -> site.x(), () -> "原选址错误");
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
