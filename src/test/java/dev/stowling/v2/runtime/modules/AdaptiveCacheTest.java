package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.RegionDefinition;
import java.util.List;
import java.util.UUID;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class AdaptiveCacheTest {
    private final BlockPosition p = new BlockPosition(1, 2, 3);
    private long minutes;
    private final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
        public Instant instant() { return Instant.ofEpochSecond(minutes * 60); }
    };
    private final AdaptiveCache model = new AdaptiveCache(clock, null);

    @Test void knownMovesNeverBecomeConsumption() {
        assertTrue(model.advice(p, "a", false).due());
        model.record(p, Map.of("a", 100), true);
        minutes += 10;
        model.record(p, Map.of("a", 20), false);
        minutes += 10;
        model.record(p, Map.of("a", 20), true);
        assertEquals(0, model.advice(p, "a", false).hourlyLoss());
        long predicted = model.advice(p, "a", false).nextCheck();
        assertTrue(model.advice(p, "a", true).nextCheck() > predicted);
        minutes = predicted / 60_000 + 1;
        assertTrue(model.advice(p, "a", false).due());
        assertFalse(model.advice(p, "a", true).due());
        model.invalidate(p);
        assertTrue(model.advice(p, "a", true).uncertain());
        model.record(p, Map.of(), true);
        assertEquals(0, model.advice(p, "a", false).hourlyLoss());
    }

    @Test void frequentLossShortensIntervalAndDecays() {
        for (int i = 0; i < 3; ++i) {
            model.record(p, Map.of("a", 30 - i * 14), true);
            minutes += 15;
        }
        var advice = model.advice(p, "a", true);
        assertTrue(advice.frequent() && advice.due() && advice.hourlyLoss() > 2);
        assertEquals(0, model.advice(p, "b", true).hourlyLoss());
        minutes += 5 * 1440;
        assertFalse(model.advice(p, "a", true).frequent());
    }

    @Test void namedWarehouseSharesEvidenceAcrossMemberRegionsOnly() {
        var a = new RegionDefinition(UUID.randomUUID(), "A", 1, 2, 3, 1, 2, 3);
        var b = new RegionDefinition(UUID.randomUUID(), "B", 2, 2, 3, 2, 2, 3);
        var c = new RegionDefinition(UUID.randomUUID(), "C", 3, 2, 3, 3, 2, 3);
        var shared = new CoordinateCatalog.Warehouse(UUID.randomUUID(), "共用",
                List.of("region:" + a.id(), "region:" + b.id()));
        var regions = Map.of(a.id(), a, b.id(), b, c.id(), c);
        var busy = new BlockPosition(2, 2, 3);
        var separate = new BlockPosition(3, 2, 3);
        model.record(busy, Map.of(), true);
        minutes += 5;
        model.record(busy, Map.of("a", 1), true);
        model.record(p, Map.of(), true);
        model.record(separate, Map.of(), true);
        model.groupBy(new WarehouseCacheAreas(Map.of(shared.id(), shared), regions, Map.of(), Map.of()).index());
        minutes += 20;
        assertTrue(model.advice(p, "", false).due());
        assertFalse(model.advice(separate, "", false).due());
        model.groupBy(new WarehouseCacheAreas(Map.of(), regions, Map.of(), Map.of()).index());
        assertFalse(model.advice(p, "", false).due());
    }

    @Test void warehouseHistoryGuidesNewBinsAndLocalHistoryTakesOver() {
        var busy = new BlockPosition(2, 2, 3);
        var quiet = new BlockPosition(10, 2, 3);
        var other = new BlockPosition(11, 2, 3);
        model.groupBy(pos -> pos.x() < 10 ? "public" : "private");
        for (int i = 0; i <= 8; i++) {
            model.record(busy, Map.of("a", i), true);
            model.record(quiet, Map.of(), true);
            minutes += 10;
        }
        assertTrue(model.advice(p, "", false).due());
        model.record(p, Map.of(), true);
        model.record(other, Map.of(), true);
        minutes += 20;
        assertTrue(model.advice(p, "", false).due());
        assertFalse(model.advice(other, "", false).due());
        for (int i = 0; i < 12; i++) {
            model.record(p, Map.of(), true);
            model.record(busy, Map.of("a", 20 + i), true);
            minutes += 20;
        }
        assertFalse(model.advice(p, "", false).due());
        assertTrue(model.advice(busy, "", false).due());
        assertEquals(new AdaptiveCache.Accuracy(12, 12), model.accuracy(p));
        assertEquals(new AdaptiveCache.Accuracy(0, 20), model.accuracy(busy));
    }

    @Test void sameChangeCountWithDifferentObservationTimesGivesDifferentAdvice() {
        var slow = new BlockPosition(5, 3, 1);
        model.record(slow, Map.of(), true);
        minutes += 230;
        model.record(p, Map.of(), true);
        minutes += 10;
        for (var pos : java.util.List.of(p, slow)) model.record(pos, Map.of("a", 3), true);
        minutes += 15;
        assertTrue(model.advice(p, "", false).due());
        assertFalse(model.advice(slow, "", false).due());
        model.invalidate(slow);
        model.record(slow, Map.of(), true);
        assertEquals(1, model.accuracy(slow).comparisons());
    }

    @Test void oldHistoryKeepsItsBaselineAndNewEvidenceSurvivesReload(@TempDir Path dir) throws Exception {
        var file = dir.resolve("warehouse.json");
        java.nio.file.Files.writeString(file, """
                [{"position":{"x":1,"y":2,"z":3},"checked":0,"sampled":0,"heat":0,"quiet":2,
                "hours":[0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0],
                "expected":{"a":5},"loss":{},"uncertain":false}]
                """);
        var old = new AdaptiveCache(clock, file);
        assertTrue(old.advice(p, "", false).known());
        minutes += 30;
        old.record(p, Map.of("a", 5), true);
        old.record(p, Map.of("a", 5), true);
        old.record(p, Map.of("a", 2), false);
        old.save();
        var restored = new AdaptiveCache(clock, file);
        assertEquals(new AdaptiveCache.Accuracy(1, 1), restored.accuracy(p));
        assertEquals(old.advice(p, "", false), restored.advice(p, "", false));
    }

    @Test void historySurvivesReload(@TempDir Path dir) {
        var file = dir.resolve("test.json");
        var first = new AdaptiveCache(clock, file);
        first.record(p, Map.of("a", 100), true);
        first.save();
        var second = new AdaptiveCache(clock, file);
        assertFalse(second.advice(p, "a", false).due());
        assertTrue(new AdaptiveCache(clock, dir.resolve("other")).advice(p, "a", false).due());
    }
}
