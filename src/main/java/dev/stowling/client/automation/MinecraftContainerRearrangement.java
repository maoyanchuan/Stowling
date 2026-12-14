package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

/** One owned chest/barrel menu. Never use player slots as a buffer. */
final class MinecraftContainerRearrangement implements TaskModuleExecutor {
    private final Minecraft minecraft;
    private final MinecraftContainerVisit visit;
    private final Function<List<ItemStack>, Optional<ContainerSlotMove>> next;
    private MinecraftContainerInteractions.Batch pending;
    private List<ItemStack> expected;
    private Map<String, Integer> inFlight;
    private int deadline;
    private int moves;
    private boolean stopping;
    private boolean inline;
    private TaskModuleResult terminal;

    MinecraftContainerRearrangement(Minecraft minecraft, ContainerTarget target,
            Function<List<ItemStack>, Optional<ContainerSlotMove>> next) {
        this.minecraft = minecraft;
        this.visit = new MinecraftContainerVisit(minecraft, target);
        this.next = next;
    }

    MinecraftContainerRearrangement(Minecraft minecraft, MinecraftContainerVisit visit,
            Function<List<ItemStack>, Optional<ContainerSlotMove>> next) {
        this.minecraft = minecraft;
        this.visit = visit;
        this.next = next;
        inline = true;
    }

    Map<String, Integer> unsettled() { return pending == null ? Map.of() : inFlight; }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (stopping && pending == null && !visit.requestedOpen()) {
            return finish(TaskModuleResult.failed("已取消箱内移动"));
        }
        var opened = visit.tick();
        if (opened.state() == TaskModuleState.FAILED) return fail(opened.message());
        if (opened.state() != TaskModuleState.SUCCEEDED) return opened;
        if (!(visit.menu() instanceof ChestMenu menu) || minecraft.player == null) {
            return fail("只支持箱子或木桶");
        }
        if (pending != null) {
            if (pending.menu != menu) return fail("整理中的箱子已更换");
            if (!pending.answered()) {
                if (minecraft.player.tickCount >= deadline) return fail("箱内移动确认超时");
                return TaskModuleResult.waiting("等待箱内移动同步");
            }
        }
        var slots = MinecraftContainerInteractions.serverContents(menu);
        if (!menu.getCarried().isEmpty() || !MinecraftContainerInteractions.serverCursorEmpty(menu)
                || !ContainerSlotMove.matches(slots, MinecraftContainerInteractions.contents(menu))
                || expected != null && !ContainerSlotMove.matches(expected, slots)) {
            return fail("箱内物品或鼠标状态发生变化，请核对");
        }
        pending = null;
        if (stopping) return fail("已停止箱内移动");
        var choice = next.apply(slots.stream().map(ItemStack::copy).toList());
        if (choice.isEmpty()) return finish(TaskModuleResult.succeeded("箱内移动完成，共 " + moves + " 次"));
        if (++moves > slots.size() * 3) return fail("箱内移动次数超过限制");
        var move = choice.get();
        try {
            expected = move.apply(slots);
        } catch (IllegalArgumentException invalid) {
            return fail(invalid.getMessage());
        }
        var indices = MinecraftContainerInteractions.slots(menu, false);
        int from = indices.get(move.from());
        int to = indices.get(move.to());
        for (int i : List.of(move.from(), move.to())) {
            var slot = menu.getSlot(indices.get(i));
            var after = expected.get(i);
            if (!slot.mayPickup(minecraft.player) || !after.isEmpty()
                    && (!slot.mayPlace(after) || slot.getMaxStackSize(after) < after.getCount())) {
                return fail("箱内格子不允许本次移动");
            }
        }
        var items = new java.util.LinkedHashMap<String, Integer>();
        for (var stack : List.of(slots.get(move.from()), slots.get(move.to()))) {
            if (!stack.isEmpty()) items.merge(MinecraftItemIdentity.key(stack), stack.getCount(), Integer::sum);
        }
        inFlight = Map.copyOf(items);
        deadline = minecraft.player.tickCount + 100;
        try {
            pending = visit.beginBatch();
            pending.click(from, 0, ContainerInput.PICKUP);
            pending.click(to, 0, ContainerInput.PICKUP);
            if (!expected.get(move.from()).isEmpty()) pending.click(from, 0, ContainerInput.PICKUP);
        } catch (IllegalStateException interrupted) {
            return fail("箱内移动中断");
        }
        return TaskModuleResult.waiting("等待箱内移动同步");
    }

    private TaskModuleResult fail(String reason) {
        return finish(pending == null ? TaskModuleResult.failed(reason)
                : TaskModuleResult.unconfirmed(reason, inFlight));
    }

    private TaskModuleResult finish(TaskModuleResult result) {
        if (inline) return terminal = result;
        var menu = visit.menu();
        if (menu == null || menu.getCarried().isEmpty()
                && (!MinecraftContainerInteractions.ready(menu)
                || MinecraftContainerInteractions.serverCursorEmpty(menu))) {
            visit.closeMenu();
        }
        return terminal = result;
    }

    public void cancel() { stopping = true; }
    public boolean safeToStop() { return terminal != null || !visit.requestedOpen() && pending == null; }
}
