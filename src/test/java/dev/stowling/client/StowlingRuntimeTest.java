package dev.stowling.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.client.menu.MenuLitematicaSnapshot;
import dev.stowling.v2.config.StartupConfiguration;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StowlingRuntimeTest {
    @Test
    void reportsMissingLitematicaWithoutAccessingMinecraft() {
        var runtime = runtimeWithSelection(null);
        assertEquals(MenuLitematicaSnapshot.unavailable("未安装投影模组。"),
                runtime.readLitematicaSelection());
    }

    @Test
    void keepsLitematicaSelectionHint() {
        var runtime = runtimeWithSelection(() -> {
            throw new IllegalStateException("请先在投影中选中一个子选区。");
        });
        assertEquals(MenuLitematicaSnapshot.empty(true, "请先在投影中选中一个子选区。"),
                runtime.readLitematicaSelection());
    }

    @Test
    void handlesUnexpectedLitematicaFailureOnWorkerThread() {
        var runtime = runtimeWithSelection(() -> {
            throw new IllegalArgumentException();
        });
        var result = CompletableFuture.supplyAsync(runtime::readLitematicaSelection).join();
        assertEquals(MenuLitematicaSnapshot.empty(true, "无法读取投影选区，请手动填写坐标。"), result);
    }

    @Test
    void keepsLitematicaCornerOrder() {
        var selected = runtimeWithSelection(() -> new AreaBounds(8, 70, 4, -3, 60, 1));
        assertEquals(MenuLitematicaSnapshot.selected(8, 70, 4, -3, 60, 1),
                selected.readLitematicaSelection());
    }

    @Test
    void exposesReadOnlyStartupIssuesOnlyInRecovery(@TempDir Path directory) throws IOException {
        assertTrue(loadRuntime(directory).startupIssues().isEmpty());

        Path file = directory.resolve("stowling.json");
        int version = AppConfig.CURRENT_SCHEMA_VERSION + 1;
        Files.writeString(file, "{\"schemaVersion\":" + version + "}");

        var issues = loadRuntime(directory).startupIssues();
        assertEquals(1, issues.size());
        assertTrue(issues.getFirst().contains(file.toString()));
        assertTrue(issues.getFirst().contains("schemaVersion " + version));
        assertThrows(UnsupportedOperationException.class, issues::clear);
    }

    private static StowlingRuntime runtimeWithSelection(Supplier<AreaBounds> reader) {
        return new StowlingRuntime(null, null, null, null, null, reader, List.of(), List.of());
    }

    private static StowlingRuntime loadRuntime(Path directory) {
        var configuration = StartupConfiguration.load(directory);
        return new StowlingRuntime(null, null, null, null, null, null,
                configuration.issues(), List.of());
    }
}
