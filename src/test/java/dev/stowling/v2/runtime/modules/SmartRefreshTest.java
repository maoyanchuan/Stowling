package dev.stowling.v2.runtime.modules;

import dev.stowling.domain.BlockPosition;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class SmartRefreshTest {
    private final BlockPosition p = new BlockPosition(1, 2, 3);
    private long minutes;
    private final Clock clock = new Clock() {
        public ZoneId getZone() { return ZoneId.of("UTC"); }
        public Clock withZone(ZoneId zone) { throw new UnsupportedOperationException(); }
        public Instant instant() { return Instant.ofEpochSecond(minutes * 60); }
    };
    private final SmartRefresh model = new SmartRefresh(clock, null);

    @Test void knownMovesNeverBecomeConsumption() {
        assertTrue(model.advice(p, "a", false).due());
        model.record(p, Map.of("a", 100), true);
        minutes += 10;
        model.record(p, Map.of("a", 20), false);
        minutes += 10;
        model.record(p, Map.of("a", 20), true);
        assertEquals(0, model.advice(p, "a", false).hourlyLoss());
        minutes += 61;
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

    @Test void historySurvivesReload(@TempDir Path dir) {
        var file = dir.resolve("test.json");
        var first = new SmartRefresh(clock, file);
        first.record(p, Map.of("a", 100), true);
        first.save();
        var second = new SmartRefresh(clock, file);
        assertFalse(second.advice(p, "a", false).due());
        assertTrue(new SmartRefresh(clock, dir.resolve("other")).advice(p, "a", false).due());
    }
}
