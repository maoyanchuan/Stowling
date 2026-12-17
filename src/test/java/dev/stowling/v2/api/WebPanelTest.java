package dev.stowling.v2.api;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.v2.api.WebPanel.Phase;
import dev.stowling.v2.config.StartupConfiguration.Issue;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WebPanelTest {
    @TempDir Path directory;
    private final AtomicInteger created = new AtomicInteger();

    private WebPanel open() {
        return new WebPanel(directory, (port, auth) -> {
            created.incrementAndGet();
            var issue = new Issue(directory.resolve("stowling.json").toString(), "repair");
            return V2ControlServer.recovery(List.of(issue), port, auth);
        });
    }

    private Path accounts() {
        return directory.resolve("stowling-web-auth.json");
    }

    private static ServerSocket bind(int port) throws IOException {
        return new ServerSocket(port, 1, InetAddress.getByName("127.0.0.1"));
    }

    private static int freePort() throws IOException {
        try (var socket = bind(0)) {
            return socket.getLocalPort();
        }
    }

    private static void await(WebPanel panel, Phase expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        while (panel.status().phase() == Phase.CHANGING && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(expected, panel.status().phase());
    }

    private static int request(int port, String path, String post) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(4));
        if (post != null) {
            builder.header("X-Stowling-Client", "web");
            builder.POST(HttpRequest.BodyPublishers.ofString(post));
        }
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(builder.build(), HttpResponse.BodyHandlers.discarding());
            return response.statusCode();
        }
    }

    @Test
    void firstStartIsOfflineAndDoesNotCreateAccountsOrLoadTheConsole() throws Exception {
        try (var panel = open()) {
            assertFalse(panel.status().settings().enabled());
            assertFalse(panel.status().settings().authentication());
            assertEquals(Phase.OFF, panel.status().phase());
            panel.apply(new WebPanelSettings(false, true, freePort()));
            await(panel, Phase.OFF);
        }
        try (var panel = open()) {
            assertTrue(panel.status().settings().authentication());
            assertEquals(Phase.OFF, panel.status().phase());
        }
        assertFalse(Files.exists(accounts()));
        assertEquals(0, created.get());
    }

    @Test
    void rebindsAndReleasesSocketsWithoutReadingDisabledAccounts() throws Exception {
        int first = freePort();
        try (var panel = open()) {
            Files.writeString(accounts(), "unreadable");
            panel.apply(new WebPanelSettings(true, false, first));
            await(panel, Phase.ON);
            assertEquals(200, request(first, "/v1/status", null));
            int second = freePort();
            panel.apply(new WebPanelSettings(true, false, second));
            await(panel, Phase.ON);
            try (var old = bind(first)) {
                assertEquals(200, request(second, "/index.html", null));
            }
            panel.apply(new WebPanelSettings(false, false, second));
            await(panel, Phase.OFF);
            try (var released = bind(second)) {
                assertEquals(second, released.getLocalPort());
            }
            assertEquals("unreadable", Files.readString(accounts()));
        }
    }

    @Test
    void loginCanBeToggledAndAccountsSurviveRestarts() throws Exception {
        int port = freePort();
        String owner = "{\"username\":\"Owner\",\"password\":\"owner-password\"}";
        var protectedPanel = new WebPanelSettings(true, true, port);
        try (var panel = open()) {
            panel.apply(protectedPanel);
            await(panel, Phase.ON);
            assertEquals(401, request(port, "/v1/status", null));
            assertEquals(201, request(port, "/v1/auth/setup", owner));
            var existing = Files.readString(accounts());
            panel.apply(new WebPanelSettings(true, false, port));
            await(panel, Phase.ON);
            assertEquals(200, request(port, "/v1/status", null));
            assertEquals(302, request(port, "/accounts.html", null));
            assertEquals(existing, Files.readString(accounts()));
        }
        try (var panel = open()) {
            await(panel, Phase.ON);
            assertEquals(200, request(port, "/v1/status", null));
            panel.apply(protectedPanel);
            await(panel, Phase.ON);
            assertEquals(401, request(port, "/v1/status", null));
            assertEquals(200, request(port, "/v1/auth/login", owner));
        }
        try (var panel = open()) {
            await(panel, Phase.ON);
            assertEquals(protectedPanel, panel.status().settings());
            assertEquals(401, request(port, "/v1/status", null));
        }
    }

    @Test
    void preservesLegacyAuthenticationAndNeverFallsBackToAnonymous() throws Exception {
        Files.writeString(accounts(), "{\"enabled\":true,\"users\":[{}]}");
        try (var panel = open()) {
            assertFalse(panel.status().settings().enabled());
            assertTrue(panel.status().settings().authentication());
            int port = freePort();
            panel.apply(new WebPanelSettings(true, true, port));
            await(panel, Phase.AUTH_ERROR);
            assertEquals(0, created.get());
            try (var released = bind(port)) {
                assertEquals(port, released.getLocalPort());
            }
        }
    }

    @Test
    void busyPortIsRecoverableEvenDuringStartup() throws Exception {
        try (var taken = bind(0)) {
            var settings = new WebPanelSettings(true, false, taken.getLocalPort());
            settings.save(directory);
            try (var panel = open()) {
                await(panel, Phase.PORT_BUSY);
                int port = freePort();
                panel.apply(new WebPanelSettings(true, false, port));
                await(panel, Phase.ON);
                assertEquals(200, request(port, "/index.html", null));
            }
        }
    }

    @Test
    void stoppingStillReleasesThePortWhenSavingFails() throws Exception {
        int port = freePort();
        try (var panel = open()) {
            panel.apply(new WebPanelSettings(true, false, port));
            await(panel, Phase.ON);
            var file = directory.resolve("stowling-web-panel.json");
            Files.move(file, directory.resolve("old.json"));
            Files.createDirectory(file);
            panel.apply(new WebPanelSettings(false, false, port));
            await(panel, Phase.SAVE_ERROR);
            try (var released = bind(port)) {
                assertEquals(port, released.getLocalPort());
            }
            Files.delete(file);
            panel.apply(panel.status().settings());
            await(panel, Phase.OFF);
            assertFalse(WebPanelSettings.load(directory).enabled());
        }
    }

    @Test
    void rejectsInvalidPortsAndUnreadablePreferencesWithoutBinding() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new WebPanelSettings(true, false, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new WebPanelSettings(true, false, 65536));
        var file = directory.resolve("stowling-web-panel.json");
        Files.writeString(file, "{\"enabled\":true,\"port\":8765}");
        try (var panel = open()) {
            assertEquals(Phase.READ_ERROR, panel.status().phase());
            assertEquals(0, created.get());
        }
    }
}
