package dev.stowling.client.automation;

import static dev.stowling.automation.WithdrawalPlacement.CARGO;
import static dev.stowling.automation.WithdrawalPlacement.HOTBAR_FIRST;
import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.automation.WithdrawalPlacement;
import java.util.Set;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class MinecraftContainerWithdrawalPlacementTest {
    @BeforeAll
    static void initialize() {
        MinecraftTestBootstrap.initialize();
    }

    private final Inventory inventory = new Inventory(null, new EntityEquipment());
    private final ChestMenu menu = new ChestMenu(MenuType.GENERIC_9x3, 1, inventory, new SimpleContainer(27), 3) {
        {
            // Expose otherwise empty equipment, offhand and foreign slots in this test menu.
            for (int index = 36; index <= 40; index++) addSlot(new Slot(inventory, index, 0, 0));
            addSlot(new Slot(new Inventory(null, new EntityEquipment()), 9, 0, 0));
        }
    };

    @AfterEach
    void clearLocks() {
        MinecraftContainerInteractions.configureLocks(Set::of);
    }

    @Test
    void cargoLeavesEmptyHotbarUntouched() {
        assertEquals(0, withdraw(20, CARGO));
        assertEquals(20, count(9));
        assertHotbarEmpty();
    }

    @Test
    void cargoFillsAllLaterPartialStacksBeforeFirstEmptySlot() {
        stone(29, 61);
        stone(35, 50);
        assertEquals(0, withdraw(22, CARGO));
        assertEquals(64, count(29));
        assertEquals(64, count(35));
        assertEquals(5, count(9));
        assertHotbarEmpty();
    }

    @Test
    void fullCargoReturnsUnplacedRemainderDespiteEmptyHotbar() {
        occupy(9, 36);
        stone(35, 60);
        assertEquals(12, withdraw(16, CARGO));
        assertEquals(64, count(35));
        assertEquals(16, withdraw(16, CARGO));
        assertHotbarEmpty();
    }

    @Test
    void functionalItemsFinishHotbarPartialThenUseHotbarEmptyBeforeCargoPartial() {
        stone(8, 61);
        stone(9, 48);
        assertEquals(0, withdraw(13, HOTBAR_FIRST));
        assertEquals(64, count(8));
        assertEquals(10, count(0));
        assertEquals(48, count(9));
    }

    @Test
    void limitedRequestSkipsAHotbarStackWithDifferentComponents() {
        occupy(0, 9);
        var named = new ItemStack(Items.STONE, 42);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("sample"));
        inventory.setItem(0, named);
        stone(8, 62);
        stone(35, 60);
        assertEquals(59, withdraw(64, 5, HOTBAR_FIRST));
        assertEquals(42, count(0));
        assertEquals(64, count(8));
        assertEquals(63, count(35));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unavailableHotbarFallsBackToCargoPartialThenCargoEmpty(boolean locked) {
        if (locked) MinecraftContainerInteractions.configureLocks(() -> Set.of(0, 1, 2, 3, 4, 5, 6, 7, 8));
        else occupy(0, 9);
        stone(35, 60);
        assertEquals(0, withdraw(14, HOTBAR_FIRST));
        assertEquals(64, count(35));
        assertEquals(10, count(9));
        for (int index = 0; index < 9; index++) {
            if (locked) assertTrue(inventory.getItem(index).isEmpty());
            else assertTrue(inventory.getItem(index).is(Items.DIRT));
        }
    }

    @ParameterizedTest
    @EnumSource(WithdrawalPlacement.class)
    void lockedPartialsAndEmptiesAreNeverDestinations(WithdrawalPlacement mode) {
        occupy(0, 36);
        stone(8, 60);
        stone(35, 50);
        inventory.setItem(0, ItemStack.EMPTY);
        inventory.setItem(9, ItemStack.EMPTY);
        stone(34, 62);
        MinecraftContainerInteractions.configureLocks(() -> Set.of(0, 8, 9, 35));
        assertEquals(12, withdraw(14, mode));
        assertEquals(64, count(34));
        assertEquals(60, count(8));
        assertEquals(50, count(35));
        assertEquals(0, count(0));
        assertEquals(0, count(9));
    }

    private int withdraw(int requested, WithdrawalPlacement mode) {
        return withdraw(requested, requested, mode);
    }

    private int withdraw(int available, int requested, WithdrawalPlacement mode) {
        Slot source = menu.getSlot(0);
        source.set(new ItemStack(Items.STONE, available));
        var plan = MinecraftContainerInteractions.planWithdrawal(menu, inventory, source.getItem(), requested, mode);
        for (var to : plan) {
            Slot destination = menu.getSlot(to.menuSlot());
            assertSame(inventory, destination.container);
            assertTrue(destination.getContainerSlot() >= 0 && destination.getContainerSlot() < 36);
            assertTrue(destination.safeInsert(source.remove(to.amount())).isEmpty());
        }
        return source.getItem().getCount();
    }

    private void assertHotbarEmpty() {
        for (int i = 0; i < 9; i++) assertEquals(0, count(i));
    }

    private void stone(int index, int amount) {
        inventory.setItem(index, new ItemStack(Items.STONE, amount));
    }

    private void occupy(int start, int end) {
        for (int i = start; i < end; i++) inventory.setItem(i, new ItemStack(Items.DIRT, 64));
    }

    private int count(int index) {
        return inventory.getItem(index).getCount();
    }
}
