package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ContainerLayoutTest {
    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    private StoragePolicy layout(String order) {
        return new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, false, order);
    }

    private List<ItemStack> prepare(List<ItemStack> slots, StoragePolicy policy, String key, int n) {
        for (int i = 0; i < 162; i++) {
            var move = ContainerLayout.next(slots, policy, Map.of(key, n), Map.of(key, 64));
            if (move.isEmpty()) return slots;
            slots = move.get().apply(slots);
        }
        throw new AssertionError("unstable layout");
    }

    @Test void fixedBothOrdersAndPriorityForMerging() {
        for (var order : List.of("fixed-loose", "fixed-box")) {
            var policy = layout(order);
            var s = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
            s.set(1, new ItemStack(Items.STICK, 31));
            s.set(0, new ItemStack(Items.SHULKER_BOX));
            var result = prepare(s, policy, "minecraft:stick", 100);
            int start = policy.boxesFirst() ? 27 : 0;
            assertEquals(List.of(start, start + 1), ContainerLayout.destinations(
                    result, policy, new ItemStack(Items.STICK)));
            assertEquals(List.of(28 - start), ContainerLayout.destinations(
                    result, policy, new ItemStack(Items.SHULKER_BOX)));
        }
    }

    @Test void compactCreatesOnlyTheNeededSpaceAndClosesGaps() {
        var s = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
        s.set(0, new ItemStack(Items.SHULKER_BOX));
        s.set(1, new ItemStack(Items.SHULKER_BOX));
        s.get(1).set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                net.minecraft.network.chat.Component.literal("second"));
        s.set(2, new ItemStack(Items.STICK, 32));
        var p = layout("compact-loose");
        var before = prepare(s, p, "minecraft:stick", 160);
        assertTrue(before.get(0).is(Items.STICK));
        assertTrue(before.get(1).isEmpty() && before.get(2).isEmpty());
        assertTrue(MinecraftItemIdentity.isBox(before.get(3)));
        assertTrue(MinecraftItemIdentity.isBox(prepare(before, p, "minecraft:stick", 0).get(1)));
        var reverse = prepare(s, layout("compact-box"), "minecraft:stick", 0);
        assertTrue(reverse.get(2).is(Items.STICK));
    }

    @Test void compactNeverBorrowsLooseQuotaForBoxNumber28() {
        var s = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
        Collections.fill(s.subList(0, 27), new ItemStack(Items.SHULKER_BOX));
        assertTrue(ContainerLayout.destinations(s, layout("compact-box"),
                new ItemStack(Items.SHULKER_BOX)).isEmpty());
        assertEquals(List.of(27), ContainerLayout.destinations(s, layout("compact-box"),
                new ItemStack(Items.STICK)));
    }
}
