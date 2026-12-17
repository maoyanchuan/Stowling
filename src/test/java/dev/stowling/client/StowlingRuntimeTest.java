package dev.stowling.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.v2.config.StartupConfiguration;
import dev.stowling.v2.model.AppConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class StowlingRuntimeTest {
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

    private static StowlingRuntime loadRuntime(Path directory) {
        var configuration = StartupConfiguration.load(directory);
        return new StowlingRuntime(null, null, null, null, null, configuration.issues(), List.of());
    }
}
