package dev.stowling.v2.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TaskDiagnosticLogTest {
    @org.junit.jupiter.api.io.TempDir java.nio.file.Path directory;

    private static java.util.Map<String, String> unpack(TaskDiagnosticLog log) throws Exception {
        var download = log.download();
        assertTrue(download.bytes().length <= 500_000);
        var entries = new java.util.HashMap<String, String>();
        try (var zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(download.bytes()))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                entries.put(entry.getName(), new String(zip.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return entries;
    }

    @Test
    void failureIncludesOnlyItsTimeWindowAcrossRotationMealsAndRestart() throws Exception {
        var clock = new MutableClock();
        clock.millis = 1_800_000_000_000L;
        var log = new TaskDiagnosticLog(4, clock);
        var failed = UUID.randomUUID();
        var meal = UUID.randomUUID();
        var path = directory.resolve("archive");
        log.enableArchive(path, "test");
        try {
            append(log, failed, "too early");
            clock.millis += 31_000;
            append(log, failed, "just before");
            assertFalse(java.nio.file.Files.exists(path));
            log.append(failed, "TASK", "2", "STORE", "ERROR", "deposit", "失败 token=secret", 1, false);
            assertTrue(unpack(log).get("异常汇总.txt").contains("不足 5 秒"));
            clock.millis += 4900;
            log.append(failed, "TASK", "", "RUN", "STATE", "FAILED", "confirmed", 1, false);
            clock.millis += 200;
            append(log, failed, "too late");
            for (int i = 0; i < 4; i++) append(log, meal, "meal" + i);
            assertTrue(log.readRun(failed).truncated());
            assertFalse(log.readRun(meal).truncated());
            var files = unpack(log);
            assertTrue(files.get("事件记录.tsv").contains("meal3"));
            assertTrue(files.get("异常现场.tsv").contains("just before"));
        } finally {
            log.closeArchive();
        }
        try (var archives = java.nio.file.Files.list(path)) {
            assertEquals(1, archives.count());
        }
        log.enableArchive(path, "test");
        try {
            String detail = unpack(log).get("异常现场.tsv");
            assertTrue(detail.contains("just before") && detail.contains("confirmed"));
            assertFalse(detail.contains("too early") || detail.contains("too late"));
            assertFalse(detail.contains("meal") || detail.contains("secret"));
            clock.millis += 86_400_000;
            assertFalse(unpack(log).containsKey("异常现场.tsv"));
        } finally {
            log.closeArchive();
        }
    }

    @Test
    void automaticSaveCompletesWithoutAnotherTickOrShutdown() throws Exception {
        var log = new TaskDiagnosticLog();
        log.enableArchive(directory, "test");
        try {
            var id = UUID.randomUUID();
            log.append(id, "TASK", "", "RUN", "INVENTORY", "inventory.missing", "余料缺失", 0, false);
            append(log, id, "已核对");
            var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(9);
            while (System.nanoTime() < deadline) {
                try (var paths = java.nio.file.Files.list(directory)) {
                    var file = paths.filter(p -> p.toString().endsWith(".zip")).findFirst();
                    if (file.isPresent()) {
                        try (var zip = new java.util.zip.ZipFile(file.get().toFile())) {
                            var data = zip.getInputStream(zip.getEntry("异常现场.tsv")).readAllBytes();
                            assertTrue(new String(data, java.nio.charset.StandardCharsets.UTF_8).contains("已核对"));
                            return;
                        }
                    }
                }
                Thread.sleep(100);
            }
            org.junit.jupiter.api.Assertions.fail("未自动保存");
        } finally {
            log.closeArchive();
        }
    }

    @Test
    void archiveKeepsTenAndPrunesOnlyItsOwnFiles() throws Exception {
        var clock = new MutableClock();
        clock.millis = 1_800_000_000_000L;
        var log = new TaskDiagnosticLog(50, clock);
        java.nio.file.Files.writeString(directory.resolve("other.zip"), "not ours");
        for (int i = 0; i < 12; i++) {
            log.enableArchive(directory, "test");
            log.append(UUID.randomUUID(), "TASK", "", "RUN", "STATE", "FAILED", "error-" + i, 0, false);
            log.closeArchive();
            clock.millis += 1000;
        }
        log.enableArchive(directory, "test");
        try {
            var files = unpack(log);
            assertTrue(files.get("异常汇总.txt").contains("error-2"));
            assertFalse(files.get("异常汇总.txt").contains("error-0"));
            assertTrue(files.get("异常现场.tsv").contains("error-11"));
        } finally {
            log.closeArchive();
        }
        try (var archives = java.nio.file.Files.list(directory)) {
            assertEquals(11, archives.count());
        }
        clock.millis += 86_400_000;
        log.enableArchive(directory, "test");
        log.closeArchive();
        try (var archives = java.nio.file.Files.list(directory)) {
            assertEquals(java.util.List.of(directory.resolve("other.zip")), archives.toList());
        }
    }

    @Test
    void normalExportKeepsLastThousandWithoutWritingFiles() throws Exception {
        var log = new TaskDiagnosticLog();
        log.enableArchive(directory, "test");
        try {
            UUID run = UUID.randomUUID();
            for (int i = 0; i < 1010; i++) append(log, run, "event-" + i);
            String rows = unpack(log).get("事件记录.tsv");
            assertEquals(1001, rows.lines().count());
            assertTrue(rows.lines().skip(1).findFirst().orElseThrow().endsWith("event-10"));
        } finally {
            log.closeArchive();
        }
        try (var files = java.nio.file.Files.list(directory)) {
            assertEquals(0, files.count());
        }
    }

    @Test
    void incompressibleDataPreservesTriggerAndLatestEventAndReportsCuts() throws Exception {
        var log = new TaskDiagnosticLog();
        log.enableArchive(directory, "test");
        try {
            var random = new java.util.Random(5);
            var bytes = new byte[1200];
            UUID run = UUID.randomUUID();
            for (int i = 0; i < 1200; i++) {
                random.nextBytes(bytes);
                append(log, run, java.util.Base64.getEncoder().encodeToString(bytes));
            }
            log.append(run, "TASK", "2", "STORE", "ERROR", "deposit", "失去确认", 1, false);
            append(log, run, "latest");
            var files = unpack(log);
            assertTrue(files.get("异常现场.tsv").contains("失去确认"));
            assertTrue(files.get("事件记录.tsv").contains("latest"));
            assertTrue(files.get("异常汇总.txt").contains("大小限制"));
        } finally {
            log.closeArchive();
        }
    }

    @Test
    void restockResultSurvivesEventRotationAndIsRemovedWithItsRun() {
        var log = new TaskDiagnosticLog(1, Clock.systemUTC());
        var run = UUID.randomUUID();
        var other = UUID.randomUUID();
        var result = new dev.stowling.v2.model.CraftRestockResult(run, 1, "完成", java.util.Map.of(), false,
                false, 0, null, null, java.util.List.of());
        log.recordRestockResult(result);
        append(log, run, "石按钮");
        append(log, other, "另一次运行");
        assertTrue(log.readRun(run).events().isEmpty());
        assertEquals(result, log.readRun(run).restockResult());
        org.junit.jupiter.api.Assertions.assertNull(log.readRun(other).restockResult());
        log.removeRuns(java.util.Set.of(run));
        org.junit.jupiter.api.Assertions.assertNull(log.readRun(run).restockResult());
    }

    @Test
    void runExportIncludesItsCleanupButNeverAnotherExecution() {
        TaskDiagnosticLog log = new TaskDiagnosticLog();
        UUID selected = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        append(log, selected, "selected-task");
        append(log, other, "other-task");
        log.append(selected, "CLEANUP", "1", "CLEANUP", "ERROR", "cleanup",
                "selected-cleanup", 100, false);

        var batch = log.readRun(selected);
        assertEquals(2, batch.events().size());
        assertTrue(batch.events().stream().allMatch(event -> selected.equals(event.runId())));
        assertEquals("CLEANUP", batch.events().getLast().phase());
        assertEquals(1, batch.firstAvailable());
        assertEquals(3, batch.latestSequence());
        assertTrue(log.readRun(UUID.randomUUID()).events().isEmpty());
    }

    @Test
    void accidentalCredentialsInStatusMessagesAreRedactedBeforeRetention() {
        TaskDiagnosticLog log = new TaskDiagnosticLog();
        append(log, UUID.randomUUID(), "Bearer private-token; password=private-password");
        String details = log.read(0, 10).events().getFirst().details();

        assertFalse(details.contains("private-token"));
        assertFalse(details.contains("private-password"));
        assertTrue(details.contains("[redacted]"));
    }
    @Test
    void unchangedWaitsHaveHeartbeatAndChangedQuantitiesAreRecordedImmediately() {
        MutableClock clock = new MutableClock();
        TaskDiagnosticLog log = new TaskDiagnosticLog(20, clock);
        UUID owner = UUID.randomUUID();
        append(log, owner, "planned=64; actual=0");
        for (int tick = 0; tick < 19; tick++) append(log, owner, "planned=64; actual=0");
        assertEquals(1, log.read(0, 20).events().size());
        clock.millis += 1000;
        append(log, owner, "planned=64; actual=0");
        append(log, owner, "planned=64; actual=32");
        var events = log.read(0, 20).events();
        assertEquals(3, events.size());
        assertEquals(19, events.get(1).repeated());
        assertEquals("planned=64; actual=32", events.getLast().details());
    }

    @Test
    void rollingHistoryReportsGapsAndCursorPagesWithoutLosingTheFinalPage() {
        TaskDiagnosticLog log = new TaskDiagnosticLog(3, Clock.systemUTC());
        UUID owner = UUID.randomUUID();
        for (int event = 0; event < 5; event++) append(log, owner, "count=" + event);
        var first = log.read(0, 2);
        assertTrue(first.truncated());
        assertEquals(3, first.firstAvailable());
        assertEquals(4, first.nextSequence());
        var last = log.read(first.nextSequence(), 2);
        assertFalse(last.truncated());
        assertEquals(5, last.nextSequence());
        assertEquals(1, last.events().size());
        assertTrue(log.read(5, 2).events().isEmpty());
        assertEquals(2, log.read(999, 2).events().size());
    }

    @Test
    void nestedScopesRestoreTheParentAndDoNotAttachUnscopedEventsToFinishedTasks() {
        TaskDiagnosticLog log = new TaskDiagnosticLog();
        UUID owner = UUID.randomUUID();
        TaskTrace.within(log, owner, "TASK", "2.1", "COLLECT", () -> {
            TaskTrace.event("CALL", "outer", "");
            TaskTrace.within(log, owner, "CLEANUP", "1", "STORE", () -> {
                TaskTrace.event("WAIT", "inner", "cache");
                return null;
            });
            TaskTrace.event("RETURN", "outer", "");
            return null;
        });
        TaskTrace.event("CALL", "unscoped", "");
        var events = log.read(0, 10).events();
        assertEquals(3, events.size());
        assertEquals("TASK", events.getLast().phase());
        assertEquals("2.1", events.getLast().step());
        assertFalse(TaskTrace.active());
    }

    private static void append(TaskDiagnosticLog log, UUID owner, String details) {
        log.append(owner, "TASK", "2.2", "DEPOSIT", "WAIT", "confirm", details, 100, true);
    }

    private static final class MutableClock extends Clock {
        private long millis;

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return Instant.ofEpochMilli(millis);
        }
    }
}
