package dev.stowling.v2.config;

import com.google.gson.Gson;
import dev.stowling.automation.PlayerInventorySnapshot;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

public final class PlayerInventoryProtectionStore {
    private static final Gson GSON = new Gson();
    private final Path path;

    public PlayerInventoryProtectionStore(Path path) {
        this.path = path.toAbsolutePath().normalize();
    }

    public PlayerInventorySnapshot load() throws IOException {
        if (!Files.exists(path)) {
            return PlayerInventorySnapshot.protection(java.util.Map.of());
        }
        PlayerInventorySnapshot snapshot = GSON.fromJson(Files.readString(path),
                PlayerInventorySnapshot.class);
        if (snapshot == null) throw new IllegalArgumentException("背包锁定配置为空");
        if (snapshot.schemaVersion() > 3) {
            throw new IllegalArgumentException("不支持的背包锁定配置版本");
        }
        if (snapshot.schemaVersion() < 3) {
            String suffix = snapshot.schemaVersion() == 2 ? ".v2.bak" : ".v1.bak";
            Path backup = path.resolveSibling(path.getFileName() + suffix);
            if (!Files.exists(backup)) Files.copy(path, backup);
        }
        return snapshot;
    }

    public void save(PlayerInventorySnapshot snapshot) {
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.createDirectories(path.getParent());
            var json = new com.google.gson.JsonObject();
            json.addProperty("schemaVersion", 3);
            json.add("stackLocks", GSON.toJsonTree(snapshot.stackLocks()));
            Files.writeString(temporary, GSON.toJson(json));
            try {
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException exception) {
                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException exception) {
            throw new IllegalStateException("无法保存背包锁定配置", exception);
        }
    }
}
