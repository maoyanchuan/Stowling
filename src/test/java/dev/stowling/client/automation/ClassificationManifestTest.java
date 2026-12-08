package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ClassificationManifestTest {
    @BeforeAll
    static void initialize() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void recordsSurfaceStacksAndContentsPerBoxWithTheirActualStackLimit() {
        var pearls = new ItemStack(Items.ENDER_PEARL, 16);
        var full = Collections.nCopies(27, pearls);
        var partial = new ArrayList<>(full);
        partial.set(26, new ItemStack(Items.ENDER_PEARL, 15));
        var named = new ItemStack(Items.ENDER_PEARL, 3);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Sample"));
        var stacks = ClassificationManifest.from(CacheSnapshot.from(List.of(ItemStack.EMPTY, pearls, box(full),
                box(partial), box(List.of(pearls, named)), box(List.of()), named))).stacks();
        assertEquals(List.of(ClassificationManifest.Kind.LOOSE, ClassificationManifest.Kind.FULL_BOX,
                ClassificationManifest.Kind.PARTIAL_BOX, ClassificationManifest.Kind.MIXED_BOX,
                ClassificationManifest.Kind.EMPTY_BOX, ClassificationManifest.Kind.LOOSE),
                stacks.stream().map(ClassificationManifest.Entry::kind).toList());
        var pearl = stacks.getFirst();
        assertEquals("minecraft:ender_pearl", pearl.key());
        assertEquals(16, pearl.count());
        assertEquals(16, pearl.stackLimit());
        assertEquals(Map.of(pearl.key(), 432), stacks.get(1).contents());
        assertEquals(Map.of(pearl.key(), 16), stacks.get(1).contentLimits());
        assertEquals(Map.of(pearl.key(), 431), stacks.get(2).contents());
        var renamed = stacks.getLast();
        assertNotEquals(pearl.key(), renamed.key());
        assertEquals(3, renamed.count());
        assertEquals(Map.of(pearl.key(), 16, renamed.key(), 3), stacks.get(3).contents());
        assertEquals(Map.of(), stacks.get(4).contents());
    }

    private static ItemStack box(List<ItemStack> contents) {
        var box = new ItemStack(Items.SHULKER_BOX);
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(contents));
        return box;
    }
}
