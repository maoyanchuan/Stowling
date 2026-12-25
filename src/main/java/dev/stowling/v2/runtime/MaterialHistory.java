package dev.stowling.v2.runtime;

import com.google.gson.Gson;
import dev.stowling.domain.BlockPosition;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** Read-only access to previously recorded deliveries for the current world. */
public final class MaterialHistory {
    public record Chest(BlockPosition position, Map<String, Integer> items) {}
    public record Entry(UUID id, UUID taskId, String scope, String dimension, long time, TaskRunState state,
            String mode, String packing, Map<String, Integer> required, Map<String, Integer> existing,
            Map<String, Integer> delivered, Map<String, Integer> remaining, List<Chest> chests) {}

    private static final Gson JSON = new Gson();
    private final List<Entry> entries = new ArrayList<>();
    private Supplier<String> scope = () -> null;

    public synchronized void configure(Path file, Supplier<String> scope) {
        this.scope = scope;
        try {
            if (Files.exists(file)) {
                var saved = JSON.fromJson(Files.readString(file), Entry[].class);
                entries.addAll(List.of(saved));
            }
        } catch (RuntimeException | IOException e) {
            warn(e);
        }
    }

    public synchronized List<Entry> forTask(UUID taskId) {
        String current = scope.get();
        return entries.stream().filter(entry -> taskId.equals(entry.taskId())
                && Objects.equals(current, entry.scope())).toList();
    }

    private static void warn(Exception e) {
        System.getLogger(MaterialHistory.class.getName()).log(System.Logger.Level.WARNING, "材料交付记录读写失败", e);
    }
}
