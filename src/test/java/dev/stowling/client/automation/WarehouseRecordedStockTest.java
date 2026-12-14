package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import red.jackf.chesttracker.api.memory.Memory;

class WarehouseRecordedStockTest {
    private final BlockPosition first = new BlockPosition(1, 64, 0);
    private final BlockPosition second = new BlockPosition(2, 64, 0);
    private final ContainerTarget chest = new ContainerTarget(first, "minecraft:chest");

    @BeforeAll static void setup() { MinecraftTestBootstrap.initialize(); }

    private static Memory memory(List<ItemStack> contents, List<BlockPos> others) {
        return new Memory(contents, null, others, Optional.of(Blocks.CHEST), 0, 0, Instant.EPOCH, null, null);
    }

    @Test void historyIsReadOnlyAndCannotReviveUnconfirmedOrPartialRecords() {
        var old = memory(List.of(new ItemStack(Items.STICK, 5)), List.of());
        var stock = new WarehouseStock(ContainerTarget::physicalPosition,
                t -> ChestTrackerInventorySource.recorded(t, first, old));
        assertEquals(5, stock.recorded(chest).orElseThrow().counts().get("minecraft:stick"));
        assertTrue(stock.lastSlotRead(chest).isEmpty());
        assertTrue(stock.contents(chest).isEmpty());
        stock.begin(chest, false).settle(Map.of("minecraft:stick", 1));
        assertTrue(stock.recorded(chest).isEmpty());
        var fresh = CacheSnapshot.from(27, List.of());
        stock.observe(chest, fresh);
        assertSame(fresh, stock.recorded(chest).orElseThrow());
        stock.observe(chest, Map.of("minecraft:stick", 10));
        assertTrue(stock.recorded(chest).isEmpty());
        stock.forget(chest);
        assertTrue(stock.recorded(chest).isEmpty());
        stock.observe(chest, fresh);
        assertSame(fresh, stock.recorded(chest).orElseThrow());
    }

    @Test void bothHalvesAndTypeMustMatch() {
        var old = memory(List.of(new ItemStack(Items.STICK)), List.of(new BlockPos(1, 64, 0)));
        var target = new ContainerTarget(first, "minecraft:chest", null, null, second);
        assertEquals(54, ChestTrackerInventorySource.recorded(target, second, old).orElseThrow().slots());
        assertTrue(ChestTrackerInventorySource.recorded(chest, second, old).isEmpty());
        assertTrue(ChestTrackerInventorySource.recorded(target, new BlockPosition(0, 64, 0), old).isEmpty());
        assertTrue(ChestTrackerInventorySource.recorded(new ContainerTarget(first, "minecraft:barrel"),
                first, memory(List.of(), List.of())).isEmpty());
    }

    @Test void distinctBoxesAreCountedOncePerVariantWithoutChangingItemTotals() {
        var mixed = new ItemStack(Items.SHULKER_BOX);
        mixed.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                new ItemStack(Items.STICK, 10), new ItemStack(Items.STICK, 3), new ItemStack(Items.STONE))));
        var full = new ItemStack(Items.SHULKER_BOX);
        full.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                java.util.Collections.nCopies(27, new ItemStack(Items.STICK, 64))));
        var old = memory(List.of(mixed, full, new ItemStack(Items.SHULKER_BOX), new ItemStack(Items.STICK, 4)), List.of());
        var container = ChestTrackerInventorySource.container("minecraft:overworld", List.of(first), old, chest.type());
        var sticks = container.items().stream().filter(e -> e.itemId().equals("minecraft:stick")).findFirst().orElseThrow();
        assertEquals(2, sticks.boxCount());
        assertEquals(1741, sticks.boxed());
        assertEquals(4, sticks.loose());
        assertEquals(1, container.items().stream().filter(e -> e.itemId().equals("minecraft:stone"))
                .findFirst().orElseThrow().boxCount());
        assertEquals(1, container.emptyBoxes());
    }
}
