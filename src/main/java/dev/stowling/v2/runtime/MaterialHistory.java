package dev.stowling.v2.runtime;

import com.google.gson.Gson;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.MaterialRequirements;
import dev.stowling.v2.runtime.modules.TaskProgress;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/** One history entry per logical collection, including deposits made while winding down. */
public final class MaterialHistory {
    public record Chest(BlockPosition position, Map<String, Integer> items) {}
    public record Entry(UUID id, UUID taskId, String scope, String dimension, long time, TaskRunState state,
            String mode, String packing, Map<String, Integer> required, Map<String, Integer> existing,
            Map<String, Integer> delivered, Map<String, Integer> remaining, List<Chest> chests) {}

    private static final Gson JSON = new Gson();
    private static final int LIMIT = 50;
    private final List<Entry> entries = new ArrayList<>();
    private Path file;
    private Supplier<String> scope = () -> null;

    public synchronized void configure(Path file, Supplier<String> scope) {
        this.scope = scope;
        try {
            if (Files.exists(file)) {
                var saved = JSON.fromJson(Files.readString(file), Entry[].class);
                entries.addAll(List.of(saved));
            }
            this.file = file;
        } catch (RuntimeException | IOException e) {
            warn(e);
        }
    }

    public synchronized List<Entry> forTask(UUID taskId) {
        String current = scope.get();
        return entries.stream().filter(entry -> taskId.equals(entry.taskId())
                && Objects.equals(current, entry.scope())).toList();
    }

    void start(TaskProgress progress) {
        var batch = MaterialBatch.of(progress);
        if (batch.scope == null) batch.scope = scope.get();
    }

    synchronized void record(TaskProgress progress, TaskRunSnapshot run, Map<String, String> params) {
        try {
            var batch = MaterialBatch.of(progress);
            var chests = new ArrayList<Chest>();
            var delivered = new LinkedHashMap<String, Integer>();
            batch.byPosition(progress).forEach((position, items) -> {
                chests.add(new Chest(position, Map.copyOf(items)));
                items.forEach((id, n) -> delivered.merge(id, n, Math::addExact));
            });
            var remaining = new LinkedHashMap<String, Integer>();
            var existing = batch.baseline == null ? Map.<String, Integer>of() : batch.baseline;
            batch.required.forEach((id, n) -> {
                int left = n - existing.getOrDefault(id, 0) - delivered.getOrDefault(id, 0);
                if (left > 0) remaining.put(id, left);
            });
            String packing = switch (batch.packing == null
                    ? MaterialRequirements.defaultStorageMode(params) : batch.packing) {
                case NORMAL -> "散装";
                case BOX_MIXED -> "混杂盒";
                case BOX_PURE -> "纯净盒";
            };
            var entry = new Entry(batch.id, run.taskId(), batch.scope, batch.dimension, run.updatedAt().toEpochMilli(),
                    run.state(), MaterialRequirements.deliveryMode(params).name(), packing, batch.required,
                    existing, Map.copyOf(delivered), Map.copyOf(remaining), List.copyOf(chests));
            entries.removeIf(old -> old.id().equals(entry.id()));
            entries.addFirst(entry);
            if (entries.size() > LIMIT) entries.subList(LIMIT, entries.size()).clear();
            if (file != null) {
                var temp = file.resolveSibling(file.getFileName() + ".tmp");
                Files.writeString(temp, JSON.toJson(entries));
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            }
        } catch (RuntimeException | IOException e) {
            warn(e);
        }
    }

    private static void warn(Exception e) {
        System.getLogger(MaterialHistory.class.getName()).log(System.Logger.Level.WARNING, "材料交付记录读写失败", e);
    }
}
