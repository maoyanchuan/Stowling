package dev.stowling.v2.api;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.runtime.TaskRunManager;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncEventStreamTest {
    private static final String EVENTS = "/v1/sync-events";
    private static final String VERSIONS = "/v1/sync-versions";
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    @TempDir Path directory;
    private final HttpClient http = HttpClient.newHttpClient();
    private final List<HttpURLConnection> streams = new ArrayList<>();
    private V2ControlServer server;
    private SyncVersionTracker tracker;
    private URI base;

    private void start(WebAuthStore auth, Duration heartbeat) throws IOException {
        var store = new ConfigStore(directory.resolve("stowling.json"));
        store.loadOrReset();
        var runs = new TaskRunManager(new V2ControlServerTest.FailedNavigation());
        var service = new V2ControlServiceImpl(store, runs, List::of);
        tracker = service.syncVersions();
        server = new V2ControlServer(new InetSocketAddress("127.0.0.1", 0), service,
                List.of(), auth, runs, heartbeat);
        server.start();
        base = URI.create("http://127.0.0.1:" + server.localAddress().getPort());
    }

    @AfterEach
    void close() {
        if (server != null) server.stop();
        streams.forEach(HttpURLConnection::disconnect);
        http.close();
    }

    private HttpRequest request(String path, String token) {
        var request = HttpRequest.newBuilder(base.resolve(path)).timeout(TIMEOUT);
        if (token != null) request.header("Cookie", "stowling_session=" + token);
        return request.build();
    }

    private JsonObject get(String path, String token, int expectedStatus) throws Exception {
        var response = http.send(request(path, token), HttpResponse.BodyHandlers.ofInputStream());
        try (var body = response.body()) {
            assertEquals(expectedStatus, response.statusCode());
            return json(new String(body.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    private static JsonObject json(String value) {
        return JsonParser.parseString(value).getAsJsonObject();
    }

    private BufferedReader open(String token) throws IOException {
        return open(token, TIMEOUT);
    }

    private BufferedReader open(String token, Duration readTimeout) throws IOException {
        var connection = (HttpURLConnection) base.resolve(EVENTS).toURL().openConnection();
        streams.add(connection);
        connection.setConnectTimeout((int) TIMEOUT.toMillis());
        connection.setReadTimeout((int) readTimeout.toMillis());
        if (token != null) connection.setRequestProperty("Cookie", "stowling_session=" + token);
        assertEquals(200, connection.getResponseCode());
        assertEquals("text/event-stream; charset=utf-8", connection.getContentType());
        assertEquals("no-cache, no-store", connection.getHeaderField("Cache-Control"));
        assertEquals("keep-alive", connection.getHeaderField("Connection"));
        assertEquals("no", connection.getHeaderField("X-Accel-Buffering"));
        return new BufferedReader(new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
    }

    private static JsonObject event(BufferedReader reader, String name) throws IOException {
        long started = System.nanoTime();
        String line = reader.readLine();
        while (": keepalive".equals(line)) {
            assertTrue(System.nanoTime() - started < TIMEOUT.toNanos(), "Timed out waiting for " + name);
            assertEquals("", reader.readLine());
            line = reader.readLine();
        }
        assertEquals("event: " + name, line);
        String data = reader.readLine();
        assertNotNull(data);
        assertTrue(data.startsWith("data: "), data);
        assertEquals("", reader.readLine());
        return json(data.substring("data: ".length()));
    }

    @Test
    void initialFrameMatchesPollingAndBurstProducesOneLatestFrame() throws Exception {
        start(WebAuthStore.disabled(), Duration.ofSeconds(15));
        var reader = open(null);
        var initial = event(reader, "sync");
        assertEquals(get(VERSIONS, null, 200), initial);
        assertEquals(8, initial.getAsJsonObject("versions").size());

        for (int i = 0; i < 100; i++) tracker.changed(Domain.RUNTIME);
        var latest = event(reader, "sync");
        assertEquals(tracker.version(Domain.RUNTIME), latest.getAsJsonObject("versions").get("runtime").getAsLong());
        tracker.setActive(true);
        var next = event(reader, "sync");
        assertTrue(next.get("active").getAsBoolean());
        assertEquals(get(VERSIONS, null, 200), next);
    }

    @Test
    void controlRequestsCompleteWithSevenOpenStreams() throws Exception {
        start(WebAuthStore.disabled(), Duration.ofSeconds(15));
        for (int i = 0; i < 7; i++) event(open(null), "sync");
        var status = http.sendAsync(request("/v1/status", null), HttpResponse.BodyHandlers.ofString());
        var versions = http.sendAsync(request(VERSIONS, null), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, status.get(3, TimeUnit.SECONDS).statusCode());
        assertEquals(200, versions.get(3, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void filtersChangesAndRefreshesGrantsUntilSessionIsRevoked() throws Exception {
        Files.writeString(directory.resolve("stowling-web-auth.json"), "{\"enabled\":true,\"users\":[]}");
        var auth = WebAuthStore.load(directory);
        start(auth, Duration.ofMillis(400));
        assertEquals("auth_required", get(EVENTS, null, 401).getAsJsonObject("error").get("code").getAsString());
        String admin = auth.setup("{\"username\":\"Owner\",\"password\":\"owner-password\"}");
        assertEquals(get(VERSIONS, admin, 200), event(open(admin), "sync"));
        var guest = auth.create(json("""
                {"username":"Guest","password":"guest-password","permissions":{"pages":{"backpack":"view"}}}
                """), false);
        String token = auth.login(json("{\"username\":\"Guest\",\"password\":\"guest-password\"}"));
        var reader = open(token);
        var initial = event(reader, "sync");
        assertEquals(get(VERSIONS, token, 200), initial);
        var visible = initial.getAsJsonObject("versions");
        assertEquals(Set.of("auth", "backpack"), visible.keySet());

        tracker.changed(Domain.DIAGNOSTICS);
        // Span a full heartbeat interval after the change (longer than the merge window).
        for (int i = 0; i < 2; i++) {
            assertEquals(": keepalive", reader.readLine());
            assertEquals("", reader.readLine());
        }
        auth.update(guest.id(), json("{\"permissions\":{\"pages\":{\"storage\":\"view\"}}}"));
        var updated = event(reader, "sync");
        assertEquals(get(VERSIONS, token, 200), updated);
        var grants = updated.getAsJsonObject("versions");
        assertEquals(Set.of("auth", "warehouse"), grants.keySet());
        assertTrue(grants.get("auth").getAsLong() > visible.get("auth").getAsLong());

        auth.revoke(guest.id());
        assertEquals(new JsonObject(), event(reader, "auth-expired"));
        assertNull(reader.readLine());
        assertEquals("auth_required", get(EVENTS, token, 401).getAsJsonObject("error").get("code").getAsString());
    }

    @Test
    void capsStreamsAndStopsWithEveryConnectionOccupied() throws Exception {
        var existingThreads = Thread.getAllStackTraces().keySet();
        start(WebAuthStore.disabled(), Duration.ofSeconds(15));
        List<BufferedReader> readers = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            var reader = open(null);
            event(reader, "sync");
            readers.add(reader);
        }
        var rejected = get(EVENTS, null, 503);
        assertEquals("sync_connection_limit", rejected.getAsJsonObject("error").get("code").getAsString());
        var scheduler = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> !existingThreads.contains(t) && t.getName().equals("stowling-sync-scheduler"))
                .findFirst().orElseThrow();
        server.stop();
        assertTrue(scheduler.join(TIMEOUT));
        for (var reader : readers) {
            try {
                assertNull(reader.readLine());
            } catch (SocketTimeoutException stillOpen) {
                throw stillOpen;
            } catch (IOException closed) {
                // HttpServer.stop(0) may close the socket before the terminating HTTP chunk.
            }
        }
    }

    @Test
    void externalConfigEditPushesWithoutAnyPollingRequest() throws Exception {
        start(WebAuthStore.disabled(), Duration.ofSeconds(15));
        var reader = open(null, Duration.ofSeconds(10));
        var before = event(reader, "sync").getAsJsonObject("versions");
        Files.writeString(directory.resolve("stowling.json"), "\n", StandardOpenOption.APPEND);
        var after = event(reader, "sync").getAsJsonObject("versions");
        for (String domain : List.of("config", "warehouse")) {
            assertEquals(before.get(domain).getAsLong() + 1, after.get(domain).getAsLong());
        }
    }

    @Test
    void trackerNotifiesOncePerChangeAfterUnlocking() {
        var versions = new SyncVersionTracker();
        List<SyncVersionTracker.Snapshot> seen = new ArrayList<>();
        Runnable listener = () -> {
            assertFalse(Thread.holdsLock(versions));
            seen.add(versions.snapshot());
        };
        versions.addListener(listener);
        versions.configChanged();
        versions.setActive(true);
        versions.setActive(true);
        versions.changed(Domain.AUTH);
        versions.removeListener(listener);
        versions.changed(Domain.SCANS);
        assertEquals(3, seen.size());
        assertEquals(versions.version(Domain.WAREHOUSE), seen.getFirst().versions().get("warehouse").longValue());
        assertTrue(seen.get(1).active());
    }
}
