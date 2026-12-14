package dev.stowling.v2.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MaterialHistoryTest {
    @Test void continuationAndCleanupShareOneRecordThatSurvivesRestart(@TempDir Path dir) {
        var file = dir.resolve("history.json");
        var history = new MaterialHistory();
        history.configure(file, () -> "world");
        var workspace = new TaskRunWorkspace();
        var progress = workspace.progress();
        var first = new ContainerTarget(new BlockPosition(1, 2, 3), "chest");
        var second = new ContainerTarget(new BlockPosition(4, 5, 6), "barrel");
        var task = UUID.randomUUID();
        history.start(progress);
        var batch = MaterialBatch.of(progress);
        batch.begin("overworld", Map.of("glass", 10));
        batch.plan(workspace, List.of(first, second), Map.of());
        batch.boxContents.put("box", Map.of("glass", 7));
        progress.recordDelivery(first.position(), Map.of("box", 1));
        history.record(progress, snapshot(task, TaskRunState.PREEMPTED), Map.of());
        assertEquals(Map.of("glass", 3), history.forTask(task).getFirst().remaining());
        history.start(progress);
        progress.recordDelivery(second.position(), Map.of("glass", 3));
        history.record(progress, snapshot(task, TaskRunState.SUCCEEDED), Map.of());
        var restored = new MaterialHistory();
        restored.configure(file, () -> "world");
        assertEquals(1, restored.forTask(task).size());
        var record = restored.forTask(task).getFirst();
        assertEquals(2, record.chests().size());
        assertEquals(Map.of("glass", 10), record.delivered());
        assertTrue(record.remaining().isEmpty());
        assertTrue(restored.forTask(UUID.randomUUID()).isEmpty());
        var other = new MaterialHistory();
        other.configure(file, () -> "other");
        assertTrue(other.forTask(task).isEmpty());
    }

    private static TaskRunSnapshot snapshot(UUID task, TaskRunState state) {
        return new TaskRunSnapshot(UUID.randomUUID(), task, "备料", TaskPriority.NORMAL,
                false, state, 0, 1, "", Instant.EPOCH, Instant.now());
    }
}
