package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.backpack.BackpackModule;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.Test;

class BackpackBoxContentsTest {
    @Test
    void boxesKeepSeparateSlotCountsAndLocksAcrossObservations() {
        MinecraftTestBootstrap.initialize();
        var named = new ItemStack(Items.STONE, 2);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("样品"));
        var first = box(new ItemStack(Items.STONE, 11), new ItemStack(Items.STONE, 9),
                new ItemStack(Items.GLASS, 8), named);
        var second = box(new ItemStack(Items.STONE, 12), new ItemStack(Items.IRON_INGOT, 5));
        var slots = new ArrayList<>(IntStream.range(0, 36).mapToObj(PlayerInventorySlot::empty)
                .toList());
        slots.set(2, slot(2, first));
        slots.set(6, slot(6, second));
        slots.set(9, slot(9, box()));
        slots.set(10, slot(10, box(new ItemStack(Items.DIRT, 3))));
        slots.set(11, slot(11, new ItemStack(Items.STONE, 1)));
        var before = snapshot(slots);
        var module = new BackpackModule(PlayerInventorySnapshot.locks(Set.of(6)), ignored -> {});
        module.restoreLocks(before);
        var view = module.inspect(before).orElseThrow();
        var boxes = view.boxes();
        assertEquals(List.of(2, 6, 9, 10), boxes.stream().map(BackpackModule.Box::slot).toList());
        assertEquals(Map.of("minecraft:stone", 20, "minecraft:glass", 8,
                MinecraftItemIdentity.key(named), 2), boxes.getFirst().contents().orElseThrow());
        assertEquals(Map.of("minecraft:stone", 12, "minecraft:iron_ingot", 5),
                boxes.get(1).contents().orElseThrow());
        assertTrue(boxes.get(1).locked());
        assertEquals(Map.of(), boxes.get(2).contents().orElseThrow());
        assertEquals(Map.of("minecraft:dirt", 3), boxes.get(3).contents().orElseThrow());
        assertEquals(1, view.unlockedItems().get("minecraft:stone"));

        slots.set(6, PlayerInventorySlot.empty(6));
        slots.set(8, slot(8, second));
        slots.set(2, slot(2, box(new ItemStack(Items.GLASS, 4))));
        var after = snapshot(slots);
        module.restoreLocks(after);
        boxes = module.inspect(after).orElseThrow().boxes();
        assertEquals(Map.of("minecraft:glass", 4), boxes.getFirst().contents().orElseThrow());
        assertEquals(8, boxes.get(1).slot());
        assertTrue(boxes.get(1).locked());
        assertTrue(module.inspect(before).isEmpty());
    }

    private static ItemStack box(ItemStack... contents) {
        var box = new ItemStack(Items.DYED_SHULKER_BOX.blue());
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(contents)));
        return box;
    }

    private static PlayerInventorySlot slot(int index, ItemStack item) {
        return new PlayerInventorySlot(index, MinecraftItemIdentity.key(item),
                MinecraftItemIdentity.base(item), item.getCount(), item.getMaxStackSize(),
                List.of(), 0, 0, MinecraftDroppedItemObserver.boxContents(item));
    }

    private static PlayerInventorySnapshot snapshot(List<PlayerInventorySlot> slots) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (var slot : slots) {
            if (slot.count() > 0) {
                counts.merge(slot.key(), slot.count(), Math::addExact);
            }
        }
        return new PlayerInventorySnapshot(counts, Map.of(), Map.of(), slots);
    }
}
