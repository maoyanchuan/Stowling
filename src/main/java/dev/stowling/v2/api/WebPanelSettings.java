package dev.stowling.v2.api;

import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;

public record WebPanelSettings(boolean enabled, boolean authentication, int port) {
    static final int DEFAULT_PORT = 8765;
    private static final String FILE = "stowling-web-panel.json";

    public WebPanelSettings {
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid web panel port");
        }
    }

    static WebPanelSettings load(Path directory) throws IOException {
        var file = directory.resolve(FILE);
        if (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)) {
            int port = Integer.getInteger("stowling.http.port", DEFAULT_PORT);
            return new WebPanelSettings(false, legacyAuthentication(directory),
                    port > 0 && port <= 65535 ? port : DEFAULT_PORT);
        }
        return read(file, false);
    }

    // Upgrades keep existing login requirements without loading any accounts or sessions.
    private static boolean legacyAuthentication(Path directory) throws IOException {
        var legacy = directory.resolve("stowling-web-auth.json");
        if (Files.notExists(legacy, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        return read(legacy, true).authentication();
    }

    private static WebPanelSettings read(Path file, boolean legacy) throws IOException {
        try (var reader = new JsonReader(Files.newBufferedReader(file))) {
            reader.setStrictness(Strictness.STRICT);
            var seen = new HashSet<String>();
            boolean enabled = false;
            boolean authentication = false;
            int port = DEFAULT_PORT;
            reader.beginObject();
            while (reader.hasNext()) {
                String key = reader.nextName();
                if (!seen.add(key)) {
                    throw new IOException("Duplicate web panel setting");
                }
                if (key.equals("enabled")) {
                    enabled = reader.nextBoolean();
                } else if (legacy) {
                    reader.skipValue();
                } else if (key.equals("authentication")) {
                    authentication = reader.nextBoolean();
                } else if (key.equals("port") && reader.peek() == JsonToken.NUMBER) {
                    port = reader.nextInt();
                } else {
                    throw new IOException("Invalid web panel setting");
                }
            }
            reader.endObject();
            if (reader.peek() != JsonToken.END_DOCUMENT || !seen.contains("enabled")
                    || !legacy && (!seen.contains("authentication") || !seen.contains("port"))) {
                throw new IOException("Incomplete web panel settings");
            }
            return legacy ? new WebPanelSettings(false, enabled, port)
                    : new WebPanelSettings(enabled, authentication, port);
        }
    }

    void save(Path directory) throws IOException {
        var json = new JsonObject();
        json.addProperty("enabled", enabled);
        json.addProperty("authentication", authentication);
        json.addProperty("port", port);
        var temp = Files.createTempFile(directory, "stowling-web-panel-", ".tmp");
        try {
            Files.writeString(temp, json.toString());
            Files.move(temp, directory.resolve(FILE), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
