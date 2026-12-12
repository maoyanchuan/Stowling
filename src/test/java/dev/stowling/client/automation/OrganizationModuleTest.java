package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.client.automation.OrganizationPlan.Kind;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OrganizationModuleTest {
    private static final StoragePolicy MIXED = new StoragePolicy(
            StorageMode.MIXED, 50, true, null, true, 27, null, false);

    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    private static ItemStack box(int sticks) {
        var box = new ItemStack(Items.SHULKER_BOX);
        var cargo = new ArrayList<ItemStack>();
        while (sticks > 0) {
            cargo.add(new ItemStack(Items.STICK, Math.min(64, sticks)));
            sticks -= 64;
        }
        box.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(cargo));
        return box;
    }

    private static List<ItemStack> sort(List<ItemStack> slots, StoragePolicy policy) {
        for (int i = 0; i < 3 * slots.size(); i++) {
            var move = OrganizationLayout.next(slots, policy);
            if (move.isEmpty()) return slots;
            slots = move.get().apply(slots);
        }
        throw new AssertionError("Layout did not converge");
    }

    @Test void oneGapBeforeThirtyOneBoxesNeedsOnlyOneMove() {
        var policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null,
                false, "compact-loose");
        var slots = new ArrayList<>(Collections.nCopies(54, box(1728)));
        Collections.fill(slots.subList(0, 22), new ItemStack(Items.STICK, 64));
        slots.set(22, ItemStack.EMPTY);
        var move = OrganizationLayout.next(slots, policy).orElseThrow();
        assertEquals(new ContainerSlotMove(53, 22), move);
        assertTrue(OrganizationLayout.next(move.apply(slots), policy).isEmpty());
    }

    @Test void tailFillPreservesSortedStacksAndFixedPartitions() {
        var slots = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
        Collections.fill(slots.subList(1, 12), new ItemStack(Items.STICK, 64));
        Collections.fill(slots.subList(28, 40), box(1728));
        slots.set(40, box(15));
        var first = OrganizationLayout.next(slots, MIXED).orElseThrow();
        assertEquals(new ContainerSlotMove(11, 0), first);
        var second = OrganizationLayout.next(first.apply(slots), MIXED).orElseThrow();
        assertEquals(new ContainerSlotMove(39, 27), second);
        var result = second.apply(first.apply(slots));
        assertEquals(new ContainerSlotMove(40, 39), OrganizationLayout.next(result, MIXED).orElseThrow());
    }

    @Test void repairChoosesAReceiverThatCanEmptyTheDonorAndSpillsPartialsFirst() {
        var slots = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
        Collections.fill(slots.subList(0, 25), box(1728));
        slots.set(25, box(1700));
        slots.set(26, box(1100));
        slots.set(27, box(400));
        var jobs = OrganizationPlan.quotaJobs(OrganizationPlan.jobs(slots, MIXED, 27), slots, MIXED);
        assertEquals(Kind.MERGE, jobs.getFirst().kind());
        assertTrue(jobs.getFirst().drainsBox());
        assertEquals(MinecraftItemIdentity.key(box(1100)), jobs.getFirst().receiver());
        assertEquals(MinecraftItemIdentity.key(box(400)), jobs.getLast().box());
        var limited = OrganizationPlan.quotaJobs(OrganizationPlan.jobs(slots, MIXED, 1), slots, MIXED);
        assertEquals(Kind.OVERFLOW_BOX, limited.getFirst().kind());
    }

    @Test void perItemOverflowCountsOnlyTheExcessAcrossStacks() {
        var policy = new StoragePolicy(StorageMode.PER_ITEM_MIXED, 50, true, null, false, 1, null);
        var slots = List.of(new ItemStack(Items.STICK, 64), new ItemStack(Items.STICK, 64),
                new ItemStack(Items.STICK, 14));
        var jobs = OrganizationPlan.jobs(slots, policy, 3);
        assertEquals(78, OrganizationPlan.batch(jobs, Kind.OVERFLOW_LOOSE, 3).get("minecraft:stick"));
        assertEquals(14, OrganizationPlan.batch(jobs, Kind.OVERFLOW_LOOSE, 1).get("minecraft:stick"));
    }

    @Test void fullChestReservesElevenSlotsOnlyAfterConfirmedOverflow() {
        var stacks = new ArrayList<>(Collections.nCopies(16, new ItemStack(Items.STICK, 64)));
        stacks.addAll(Collections.nCopies(38, box(1728)));
        Collections.shuffle(stacks, new Random(27));
        int sent = 0;
        while (true) {
            stacks = new ArrayList<>(sort(stacks, MIXED));
            var jobs = OrganizationPlan.jobs(stacks, MIXED, 27);
            if (jobs.isEmpty()) break;
            assertEquals(Kind.OVERFLOW_BOX, jobs.getFirst().kind());
            assertEquals(38 - sent, stacks.stream().filter(MinecraftItemIdentity::isBox).count());
            stacks.set(53, ItemStack.EMPTY);
            assertTrue(++sent <= 11);
        }
        assertEquals(11, sent);
        assertTrue(stacks.subList(0, 16).stream().allMatch(s -> s.is(Items.STICK)));
        assertTrue(stacks.subList(16, 27).stream().allMatch(ItemStack::isEmpty));
        assertTrue(stacks.subList(27, 54).stream().allMatch(MinecraftItemIdentity::isBox));
        assertTrue(OrganizationLayout.next(stacks, MIXED).isEmpty());
    }

    @Test void partialStacksMergeAndFullBoxesComeBeforePartialsAcrossPermutations() {
        var stacks = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
        stacks.set(0, box(64));
        stacks.set(1, box(1728));
        stacks.set(2, new ItemStack(Items.STICK, 41));
        stacks.set(3, new ItemStack(Items.STICK, 54));
        stacks.set(4, new ItemStack(Items.STICK, 64));
        var named = new ItemStack(Items.STICK, 5);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Sample"));
        stacks.set(5, named);
        for (int i = 0; i < 25; i++) {
            Collections.shuffle(stacks, new Random(i));
            var result = sort(stacks, MIXED);
            assertEquals(64, result.get(0).getCount());
            assertEquals(64, result.get(1).getCount());
            assertEquals(164, result.subList(0, 27).stream().mapToInt(ItemStack::getCount).sum());
            assertTrue(result.stream().anyMatch(s -> ItemStack.matches(s, named)));
            assertTrue(MinecraftItemIdentity.full(result.get(27)));
            assertTrue(ItemStack.matches(box(64), result.get(28)));
            assertTrue(OrganizationLayout.next(result, MIXED).isEmpty());
        }
    }

    @Test void plansRefillAndConsolidationWithoutBreakingFullBoxPolicy() {
        var stacks = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
        stacks.set(27, box(1728));
        assertTrue(OrganizationPlan.jobs(stacks, MIXED, 27).isEmpty());
        var allowFull = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null, true);
        assertEquals(1728, OrganizationPlan.jobs(stacks, allowFull, 27).getFirst().count());
        stacks.set(28, box(1119));
        var refill = OrganizationPlan.jobs(stacks, MIXED, 2).getFirst();
        assertEquals(Kind.REFILL, refill.kind());
        assertEquals(128, refill.count());
        assertFalse(refill.drainsBox());
        for (int i = 0; i < 27; i++) stacks.set(i, new ItemStack(Items.STICK, 64));
        stacks.set(29, box(320));
        var merge = OrganizationPlan.jobs(stacks, MIXED, 27).getFirst();
        assertEquals(Kind.MERGE, merge.kind());
        assertEquals(320, merge.count());
        assertTrue(merge.drainsBox());
        assertEquals(MinecraftItemIdentity.key(box(1119)), merge.receiver());
        stacks.set(29, box(0));
        assertEquals(Kind.RETURN_EMPTY, OrganizationPlan.jobs(stacks, MIXED, 27).getFirst().kind());
    }

    @Test void repairUsesConfiguredOrderAndLeavesSpaceForWaitingDelivery() {
        var policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, true, 27, null,
                false, "fixed-box");
        var slots = new ArrayList<>(Collections.nCopies(54, ItemStack.EMPTY));
        slots.set(0, new ItemStack(Items.STICK, 64));
        slots.set(40, box(15));
        var result = sort(slots, policy);
        assertTrue(result.get(27).is(Items.STICK));
        assertTrue(MinecraftItemIdentity.isBox(result.getFirst()));
        var jobs = OrganizationPlan.jobs(result, policy, 27);
        assertEquals(Kind.REFILL, jobs.getFirst().kind());
        assertTrue(OrganizationPlan.quotaJobs(jobs, result, policy).isEmpty());
        Collections.fill(slots.subList(1, 29), box(1728));
        jobs = OrganizationPlan.jobs(slots, policy, 27);
        assertEquals(Kind.OVERFLOW_BOX,
                OrganizationPlan.quotaJobs(jobs, slots, policy).getFirst().kind());
    }

    @Test void singleChestUsesConfiguredPercentageAndLeavesMixedBoxesIntact() {
        var stacks = new ArrayList<>(Collections.nCopies(27, ItemStack.EMPTY));
        var mixed = box(0);
        mixed.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                List.of(new ItemStack(Items.STICK), new ItemStack(Items.GLASS))));
        stacks.set(0, mixed);
        stacks.set(13, box(50));
        var policy = new StoragePolicy(StorageMode.MIXED, 50, true, null, false);
        var sorted = sort(stacks, policy);
        assertTrue(sorted.subList(0, 13).stream().allMatch(ItemStack::isEmpty));
        assertEquals(2, sorted.subList(13, 15).stream().filter(MinecraftItemIdentity::isBox).count());
        assertTrue(OrganizationPlan.jobs(sorted, policy, 27).isEmpty());
        assertTrue(sorted.stream().anyMatch(s -> ItemStack.matches(mixed, s)));
    }
}
