package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.runtime.modules.ClassificationBatch;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;

/** Surface quantities are kept separately from contents. A box can leave its source only once. */
final class WarehouseCargo {
    final Map<ContainerTarget, Map<String, Integer>> sources = new LinkedHashMap<>();
    private final Map<String, ClassificationManifest.Entry> identities = new LinkedHashMap<>();
    private final WarehouseCatalog catalog;
    private final WarehouseCatalog.Route fixed;
    private final TaskExecutionContext context;

    WarehouseCargo(TaskExecutionContext context, WarehouseDistribution.Order plan, WarehouseDeliveryPolicy policy) {
        fixed = policy.fixedTargets().isEmpty() ? null
                : new WarehouseCatalog.Route(0, policy.fixedTargets(), null, null);
        this.context = context;
        catalog = new WarehouseCatalog(plan.zones(), id -> {
            var options = context.categoryZones().get(id).categoryOptions();
            return options == null || options.unstackableOverflowRef().isEmpty()
                    ? null : ResourceReference.parse(options.unstackableOverflowRef());
        });
        plan.source().forEach((target, manifest) -> {
            var quantities = new LinkedHashMap<String, Integer>();
            for (var stack : manifest.stacks()) {
                identities.put(stack.key(), stack);
                stack.contents().forEach((key, count) -> identities.putIfAbsent(key,
                        new ClassificationManifest.Entry(key, count, stack.contentLimits().get(key),
                                ClassificationManifest.Kind.LOOSE, Map.of(), Map.of())));
                quantities.merge(stack.key(), stack.count(), Math::addExact);
            }
            sources.put(target, quantities);
        });
    }

    void observeBackpack(Minecraft client, ClassificationBatch batch) {
        var boxes = new LinkedHashMap<Integer, dev.stowling.backpack.BackpackModule.Box>();
        batch.boxes().forEach(box -> boxes.put(box.slot(), box));
        var stacks = new ArrayList<ItemStack>();
        var locked = context.inventory().lockedSlots();
        var slots = client.player.getInventory().getNonEquipmentItems();
        for (int i = 0; i < slots.size(); i++) {
            var stack = slots.get(i);
            if (locked.contains(i) || stack.isEmpty()) continue;
            var key = MinecraftItemIdentity.key(stack);
            if (!batch.items().containsKey(key)) continue;
            if (MinecraftItemIdentity.isBox(stack)) {
                var box = boxes.get(i);
                if (box == null || !box.key().equals(key) || box.contents().isEmpty()) {
                    throw new IllegalStateException("背包第 " + (i + 1) + " 格潜影盒缺少明细，请核对");
                }
            }
            stacks.add(stack);
        }
        for (var entry : ClassificationManifest.from(CacheSnapshot.from(stacks)).stacks()) {
            identities.put(entry.key(), entry);
            entry.contents().forEach((key, count) -> identities.putIfAbsent(key,
                    new ClassificationManifest.Entry(key, count, entry.contentLimits().get(key),
                            ClassificationManifest.Kind.LOOSE, Map.of(), Map.of())));
        }
    }

    ClassificationManifest.Entry identity(String key) {
        var entry = identities.get(key);
        if (entry == null) throw new IllegalStateException("缺少物品明细 " + key);
        return entry;
    }

    WarehouseCatalog.Route route(String key, int stackLimit) {
        return fixed != null ? fixed : catalog.route(key, stackLimit);
    }
}
