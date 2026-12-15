package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ShulkerOperationsPort.PlacementFailure;
import dev.stowling.client.automation.MinecraftShulkerSites.Candidate;
import dev.stowling.client.automation.MinecraftShulkerSites.Selection;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MinecraftShulkerSitesTest {
    private static final BlockPosition CENTER = new BlockPosition(63435, 200, 63551);

    @Test
    void recordsOneReasonPerRejectedCellAndKeepsAvailableCells() {
        var counts = new MinecraftShulkerSites.SiteCounts();
        assertTrue(counts.accept(null));
        assertFalse(counts.accept("支撑面不合格"));
        assertFalse(counts.accept("支撑面不合格"));
        assertFalse(counts.accept("无相邻站位"));
        assertEquals("本范围检查=4，可用=1，排除={支撑面不合格=2, 无相邻站位=1}", counts.summary(4));
    }

    @Test
    void defaultAreasExpandAroundTheRoundedStandingLayer() {
        var secondTierSite = new BlockPosition(63432, 201, 63551);
        var thirdTierSite = CENTER.offset(4, 2, 0);
        for (double feetY : List.of(199.5, 199.875, 199.9375, 200.0, 200.0625)) {
            var areas = MinecraftShulkerSites.searchAreas(CENTER.x(), feetY, CENTER.z(), null);
            assertEquals(3, areas.size());
            for (int tier = 0; tier < areas.size(); tier++) {
                var area = areas.get(tier);
                int radius = 2 + tier;
                assertEquals(CENTER.offset(-radius, -tier, -radius),
                        new BlockPosition(area.minX(), area.minY(), area.minZ()));
                assertEquals(CENTER.offset(radius, tier, radius),
                        new BlockPosition(area.maxX(), area.maxY(), area.maxZ()));
            }
            assertFalse(areas.get(0).contains(secondTierSite));
            assertTrue(areas.get(1).contains(secondTierSite));
            assertFalse(areas.get(1).contains(thirdTierSite));
            assertTrue(areas.get(2).contains(thirdTierSite));
        }
    }

    @Test
    void stopsAtTheFirstTierWithBothSiteAndStand() {
        var areas = MinecraftShulkerSites.searchAreas(CENTER.x(), CENTER.y(), CENTER.z(), null);
        for (int tier = 0; tier < areas.size(); tier++) {
            var target = areas.get(tier);
            var site = new BlockPosition(target.minX(), CENTER.y(), CENTER.z());
            var found = new Selection(new Candidate(site, site.offset(1, 0, 0)), null);
            var scanned = new ArrayList<AreaBounds>();
            var result = MinecraftShulkerSites.selectAreas(areas, area -> {
                scanned.add(area);
                return area.contains(site) ? found : new Selection(null, PlacementFailure.NO_REACHABLE_STAND);
            });
            assertEquals(found, result);
            assertEquals(areas.subList(0, tier + 1), scanned);
        }
    }

    @Test
    void specifiedAreaIsTheOnlyScanEvenWhenItHasNoValidSite() {
        var fixed = PackingStandSearch.bounds(CENTER.offset(10, 1, 0), 1, 0);
        var areas = MinecraftShulkerSites.searchAreas(CENTER.x(), CENTER.y(), CENTER.z(), fixed);
        var scanned = new ArrayList<AreaBounds>();
        var missing = new Selection(null, PlacementFailure.NO_VALID_SITE);
        var result = MinecraftShulkerSites.selectAreas(areas, area -> {
            scanned.add(area);
            return missing;
        });
        assertEquals(List.of(fixed), scanned);
        assertEquals(missing, result);
    }

    @Test
    void exhaustedSearchRemembersAValidSiteWithoutAStand() {
        var areas = MinecraftShulkerSites.searchAreas(CENTER.x(), CENTER.y(), CENTER.z(), null);
        for (var firstFailure : List.of(PlacementFailure.NO_VALID_SITE, PlacementFailure.NO_REACHABLE_STAND)) {
            var scanned = new ArrayList<AreaBounds>();
            var result = MinecraftShulkerSites.selectAreas(areas, area -> {
                scanned.add(area);
                return new Selection(null, scanned.size() == 1 ? firstFailure : PlacementFailure.NO_VALID_SITE);
            });
            assertEquals(areas, scanned);
            assertEquals(new Selection(null, firstFailure), result);
        }
    }
}
