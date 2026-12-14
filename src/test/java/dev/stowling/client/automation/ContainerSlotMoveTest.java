package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class ContainerSlotMoveTest {
    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    @Test void movesAndSwapsWithoutUsingPlayerSlots() {
        var wood = new ItemStack(Items.STICK, 16);
        var box = new ItemStack(Items.SHULKER_BOX);
        var move = new ContainerSlotMove(0, 1);
        assertTrue(ContainerSlotMove.matches(List.of(box, wood), move.apply(List.of(wood, box))));
        assertTrue(ContainerSlotMove.matches(List.of(ItemStack.EMPTY, wood),
                move.apply(List.of(wood, ItemStack.EMPTY))));
        assertThrows(IllegalArgumentException.class, () -> move.apply(List.of(wood)));
        assertThrows(IllegalArgumentException.class, () -> new ContainerSlotMove(0, 0));
        assertThrows(IllegalArgumentException.class, () -> move.apply(List.of(ItemStack.EMPTY, wood)));
    }

    @Test void mergesOnlyIdenticalComponentsAndChecksRemainders() {
        var a = new ItemStack(Items.ENDER_PEARL, 10);
        var b = new ItemStack(Items.ENDER_PEARL, 12);
        var move = new ContainerSlotMove(0, 1);
        var result = move.apply(List.of(a, b));
        assertEquals(List.of(6, 16), result.stream().map(ItemStack::getCount).toList());
        assertEquals(10, a.getCount());
        assertFalse(ContainerSlotMove.matches(result, List.of(a, b)));
        assertThrows(IllegalArgumentException.class, () -> move.apply(result));
        assertTrue(move.apply(List.of(a, b.copyWithCount(3))).getFirst().isEmpty());
        b.set(DataComponents.CUSTOM_NAME, Component.literal("Sample"));
        assertTrue(ContainerSlotMove.matches(List.of(b, a), move.apply(List.of(a, b))));
        assertFalse(ContainerSlotMove.matches(List.of(a), List.of(b.copyWithCount(10))));
    }
}
