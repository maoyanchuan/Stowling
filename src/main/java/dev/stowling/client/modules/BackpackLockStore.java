package dev.stowling.client.modules;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class BackpackLockStore {
    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .disableHtmlEscaping()
            .create();

    public record SavedLock(String itemId, Set<String> allowedActors) {
        public SavedLock {
            if (itemId == null || itemId.isBlank()) {
                throw new IllegalArgumentException("物品标识不能为空");
            }
            itemId = itemId.strip();
            allowedActors = allowedActors == null ? Set.of() : Set.copyOf(allowedActors);
        }
    }

    private final Path file;
    private final Map<String, Map<Integer, SavedLock>> byPlayer = new LinkedHashMap<>();
    private boolean loaded;

    public BackpackLockStore(Path file) {
        this.file = Objects.requireNonNull(file, "file").toAbsolutePath().normalize();
    }

    public synchronized Map<Integer, SavedLock> locksFor(String playerId) {
        ensureLoaded();
        if (playerId == null || playerId.isBlank()) {
            return Map.of();
        }
        Map<Integer, SavedLock> locks = byPlayer.get(playerId);
        return locks == null ? Map.of() : Map.copyOf(locks);
    }

    public synchronized void saveSlot(String playerId, int slotIndex, String itemId,
            Set<String> allowedActors) {
        ensureLoaded();
        if (playerId == null || playerId.isBlank() || itemId == null || itemId.isBlank()) {
            return;
        }
        var slots = byPlayer.computeIfAbsent(playerId, ignored -> new LinkedHashMap<>());
        slots.put(slotIndex, new SavedLock(itemId, allowedActors));
        persist();
    }

    public synchronized void removeSlot(String playerId, int slotIndex) {
        ensureLoaded();
        if (playerId == null || playerId.isBlank()) {
            return;
        }
        var slots = byPlayer.get(playerId);
        if (slots == null || slots.remove(slotIndex) == null) {
            return;
        }
        if (slots.isEmpty()) {
            byPlayer.remove(playerId);
        }
        persist();
    }

    private void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        if (Files.notExists(file)) {
            return;
        }
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(content);
            if (!parsed.isJsonObject()) {
                return;
            }
            JsonObject root = parsed.getAsJsonObject();
            JsonObject players = root.has("players") && root.get("players").isJsonObject()
                    ? root.getAsJsonObject("players") : root;
            for (var playerEntry : players.entrySet()) {
                if (!playerEntry.getValue().isJsonObject()) {
                    continue;
                }
                var slots = new LinkedHashMap<Integer, SavedLock>();
                for (var slotEntry : playerEntry.getValue().getAsJsonObject().entrySet()) {
                    if (!slotEntry.getValue().isJsonObject()) {
                        continue;
                    }
                    int index;
                    try {
                        index = Integer.parseInt(slotEntry.getKey());
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                    if (index < 0 || index >= 36) {
                        continue;
                    }
                    JsonObject obj = slotEntry.getValue().getAsJsonObject();
                    if (!obj.has("itemId") || !obj.get("itemId").isJsonPrimitive()) {
                        continue;
                    }
                    String itemId = obj.get("itemId").getAsString();
                    var actors = new LinkedHashSet<String>();
                    if (obj.has("allowedActors") && obj.get("allowedActors").isJsonArray()) {
                        for (JsonElement actor : obj.getAsJsonArray("allowedActors")) {
                            if (actor.isJsonPrimitive() && actor.getAsJsonPrimitive().isString()) {
                                String value = actor.getAsString().strip();
                                if (!value.isEmpty()) {
                                    actors.add(value);
                                }
                            }
                        }
                    }
                    if (!itemId.isBlank()) {
                        slots.put(index, new SavedLock(itemId, actors));
                    }
                }
                if (!slots.isEmpty()) {
                    byPlayer.put(playerEntry.getKey(), slots);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // Keep running cleanly if lock file is unreadable; next save will rewrite it.
        }
    }

    private void persist() {
        try {
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            JsonObject root = new JsonObject();
            JsonObject players = new JsonObject();
            for (var playerEntry : byPlayer.entrySet()) {
                JsonObject slots = new JsonObject();
                for (var slotEntry : playerEntry.getValue().entrySet()) {
                    JsonObject obj = new JsonObject();
                    obj.addProperty("itemId", slotEntry.getValue().itemId());
                    var actorArray = new com.google.gson.JsonArray();
                    for (String actor : slotEntry.getValue().allowedActors()) {
                        actorArray.add(actor);
                    }
                    obj.add("allowedActors", actorArray);
                    slots.add(Integer.toString(slotEntry.getKey()), obj);
                }
                players.add(playerEntry.getKey(), slots);
            }
            root.add("players", players);
            String json = GSON.toJson(root);
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
            // Non-fatal persistence failure should not crash client gameplay.
        }
    }
}
