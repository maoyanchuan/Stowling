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
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MinecraftShulkerSiteRecoveryTest {
    private static final BlockPosition PIT = new BlockPosition(0, 63, 0);
    private static final BlockPosition OPEN = new BlockPosition(1, 64, 0);
    private static final BlockPosition FROM_HERE = new BlockPosition(2, 64, 0);

    @BeforeAll
    static void initializeRegistries() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void disabledUsesOriginalDistanceAndFallbackWithoutInspectingRecoverySpace() {
        Function<BlockPosition, RecoveryAccess> noChecks = site -> {
            throw new AssertionError("Disabled recovery check inspected " + site);
        };
        assertEquals(PIT, select(List.of(FROM_HERE, PIT, OPEN), null, false, noChecks));
        assertEquals(PIT, select(List.of(), PIT, false, noChecks));
        assertEquals("原选址错误", assertThrows(IllegalStateException.class,
                () -> select(List.of(), null, false, noChecks)).getMessage());
    }

    @Test
    void filtersPitsAndPrefersSettledReachablePositionsWithinTheSearchArea() {
        assertEquals(RecoveryAccess.BLOCKED, access(PIT, false));
        assertEquals(RecoveryAccess.OPEN, access(OPEN, false));
        assertEquals(RecoveryAccess.FROM_HERE, access(FROM_HERE, true));
        assertEquals(RecoveryAccess.OPEN, access(FROM_HERE, false));
        assertEquals(FROM_HERE, select(List.of(PIT, OPEN, FROM_HERE), null, true, site -> access(site, true)));
        assertEquals(OPEN, select(List.of(FROM_HERE, OPEN, PIT), null, true, site -> access(site, false)));
        assertEquals(OPEN, select(List.of(PIT, OPEN), FROM_HERE, true, site -> access(site, true)));
    }

    @Test
    void fallbackMustPassTheSameRecoveryCheck() {
        assertEquals(OPEN, select(List.of(PIT), OPEN, true, site -> access(site, true)));
        var error = assertThrows(IllegalStateException.class,
                () -> select(List.of(PIT), PIT, true, site -> access(site, true)));
        assertTrue(error.getMessage().contains("同层 3×3 内至少需要一个可站立的回收空间"));
    }

    private static BlockPosition select(List<BlockPosition> sites, BlockPosition fallback,
            boolean enabled, Function<BlockPosition, RecoveryAccess> access) {
        return MinecraftStorageAutomation.selectPackingSite(sites, () -> Optional.ofNullable(fallback),
                enabled, access, site -> site.x(), () -> "原选址错误");
    }

    private static RecoveryAccess access(BlockPosition site, boolean reachable) {
        return MinecraftShulkerAction.recoveryAccess(site, site.equals(FROM_HERE), reachable,
                stand -> {
                    assertEquals(site.y(), stand.y());
                    assertFalse(site.equals(stand));
                    // All eight neighbors around the pit are full blocks at the proposed box height.
                    // The open site has only one supported diagonal stance.
                    int y = stand.y();
                    var floor = Shapes.box(stand.x(), y - 1, stand.z(), stand.x() + 1, y, stand.z() + 1);
                    var wall = Shapes.box(stand.x(), y, stand.z(), stand.x() + 1, y + 1, stand.z() + 1);
                    var collisions = site.equals(OPEN) && stand.equals(site.offset(1, 0, 1))
                            ? List.of(floor) : List.of(floor, wall);
                    return canStand(site, stand, collisions, List.of());
                });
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
