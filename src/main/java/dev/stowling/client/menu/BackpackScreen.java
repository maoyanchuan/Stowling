package dev.stowling.client.menu;

import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.v2.control.PlayerInventoryResponse;
import dev.stowling.v2.control.SyncVersionTracker.Domain;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;

final class BackpackScreen extends MenuScreen {
    private static final int SLOT_SIZE = 24;
    private static final int SLOT_STEP = 26;
    private static final int GRID_TOP = CONTENT_Y + 6;
    private final MenuContext context;
    private PlayerInventoryResponse snapshot;
    private int selectedSlot = -1;
    private Component feedback;
    private boolean feedbackError;
    private boolean busySaving;
    private CompletableFuture<PlayerInventoryResponse> loading;
    private long backpackVersion;
    private int ticks;
    private final Map<Integer, SlotCell> cells = new HashMap<>();
    private Button lockButton;
    private Button unlockButton;

    private record SlotCell(int slotIndex, int x, int y, Button button) {}

    BackpackScreen(MenuContext context) {
        super(null, label("backpack"));
        this.context = context;
    }

    @Override
    protected void init() {
        addNavBar(context, ConsoleSection.BACKPACK);
        int left = panelLeft();
        addButton(Component.translatable("menu.returnToGame"), left, footerY(), 84, this::onClose);
        if (!context.available()) {
            return;
        }
        addButton(label("refresh"), left + 88, footerY(), 64, this::refresh);

        cells.clear();
        for (int order = 0; order < 36; order++) {
            int slotIndex = (order + 9) % 36;
            int col = order % 9;
            int row = order / 9;
            int x = left + col * SLOT_STEP;
            int y = GRID_TOP + row * SLOT_STEP + (row == 3 ? 6 : 0);
            int target = slotIndex;
            var btn = Button.builder(Component.empty(), ignored -> selectSlot(target))
                    .bounds(x, y, SLOT_SIZE, SLOT_SIZE).build();
            addRenderableWidget(btn);
            cells.put(slotIndex, new SlotCell(slotIndex, x, y, btn));
        }

        int detailX = left + 9 * SLOT_STEP + 14;
        int detailY = GRID_TOP + 110;
        lockButton = addButton(label("backpack_lock"), detailX, detailY, 80,
                () -> setLocked(true));
        unlockButton = addButton(label("backpack_unlock"), detailX + 84, detailY, 80,
                () -> setLocked(false));
        updateSlotWidgets();
        refresh();
    }

    private void selectSlot(int slotIndex) {
        selectedSlot = slotIndex;
        updateSlotWidgets();
    }

    private void refresh() {
        var controls = context.controls();
        if (controls == null || loading != null) {
            return;
        }
        backpackVersion = controls.syncVersions().version(Domain.BACKPACK);
        loading = CompletableFuture.supplyAsync(controls::playerInventory);
    }

    @Override
    public void tick() {
        var controls = context.controls();
        if (controls == null) {
            return;
        }
        if (loading != null && loading.isDone()) {
            try {
                snapshot = loading.join();
                updateSlotWidgets();
            } catch (CompletionException error) {
                setFeedback(label("load_failed"), true);
            } finally {
                loading = null;
            }
        }
        if (++ticks % 15 == 0
                && controls.syncVersions().version(Domain.BACKPACK) != backpackVersion) {
            refresh();
        }
    }

    private PlayerInventorySlot findSlot(int slotIndex) {
        if (snapshot == null || slotIndex < 0) {
            return null;
        }
        for (var slot : snapshot.slots()) {
            if (slot.index() == slotIndex) {
                return slot;
            }
        }
        return null;
    }

    private PlayerInventoryResponse.Item findItem(String key) {
        if (snapshot == null || key == null) {
            return null;
        }
        for (var item : snapshot.items()) {
            if (key.equals(item.key())) {
                return item;
            }
        }
        return null;
    }

    private ItemStack liveStack(int slotIndex) {
        if (minecraft != null && minecraft.player != null && slotIndex >= 0 && slotIndex < 36) {
            var stack = minecraft.player.getInventory().getItem(slotIndex);
            if (!stack.isEmpty()) {
                return stack;
            }
        }
        var slot = findSlot(slotIndex);
        if (slot == null || slot.count() <= 0) {
            return ItemStack.EMPTY;
        }
        var item = findItem(slot.key());
        return item == null ? ItemStack.EMPTY : MenuItems.stackForId(item.itemId());
    }

    private void updateSlotWidgets() {
        for (var cell : cells.values()) {
            var slot = findSlot(cell.slotIndex());
            if (slot != null && slot.count() > 0) {
                var item = findItem(slot.key());
                String name = item == null ? slot.key() : item.name();
                boolean locked = snapshot.lockedSlots().contains(cell.slotIndex());
                String tip = name + " ×" + slot.count() + (locked ? " [已锁定]" : "");
                cell.button().setTooltip(Tooltip.create(Component.literal(tip)));
            } else {
                cell.button().setTooltip(null);
            }
        }
        var slot = findSlot(selectedSlot);
        boolean canEdit = snapshot != null && snapshot.available() && !snapshot.busy()
                && !busySaving && slot != null && slot.count() > 0;
        boolean locked = canEdit && snapshot.lockedSlots().contains(selectedSlot);
        if (lockButton != null) {
            lockButton.visible = slot != null && slot.count() > 0;
            lockButton.active = canEdit && !locked;
        }
        if (unlockButton != null) {
            unlockButton.visible = slot != null && slot.count() > 0;
            unlockButton.active = canEdit && locked;
        }
    }

    private void setLocked(boolean locked) {
        var controls = context.controls();
        if (controls == null || snapshot == null || selectedSlot < 0 || busySaving) {
            return;
        }
        String revision = snapshot.revision();
        int target = selectedSlot;
        busySaving = true;
        updateSlotWidgets();
        setFeedback(label("saving"), false);
        CompletableFuture.supplyAsync(() ->
                controls.setPlayerInventoryLocked(revision, target, locked))
                .whenComplete((next, failure) -> minecraft.execute(() -> {
                    busySaving = false;
                    if (failure == null && next != null) {
                        snapshot = next;
                        setFeedback(label(locked ? "backpack_locked_ok" : "backpack_unlocked_ok"),
                                false);
                    } else {
                        String msg = failure != null && failure.getCause() != null
                                && failure.getCause().getMessage() != null
                                ? failure.getCause().getMessage()
                                : label("action_failed").getString();
                        setFeedback(Component.literal(msg), true);
                        refresh();
                    }
                    updateSlotWidgets();
                }));
    }

    private void setFeedback(Component message, boolean error) {
        feedback = message;
        feedbackError = error;
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int x, int y, float delta) {
        super.extractRenderState(graphics, x, y, delta);
        int left = panelLeft();
        if (!context.available()) {
            graphics.textWithWordWrap(font, label("unavailable"), left, CONTENT_Y,
                    panelWidth(), 0xFFFF8888, true);
            return;
        }
        for (var cell : cells.values()) {
            int cx = cell.x();
            int cy = cell.y();
            if (cell.slotIndex() == selectedSlot) {
                graphics.fill(cx - 1, cy - 1, cx + SLOT_SIZE + 1, cy, 0xFFFFFFFF);
                graphics.fill(cx - 1, cy + SLOT_SIZE, cx + SLOT_SIZE + 1,
                        cy + SLOT_SIZE + 1, 0xFFFFFFFF);
                graphics.fill(cx - 1, cy, cx, cy + SLOT_SIZE, 0xFFFFFFFF);
                graphics.fill(cx + SLOT_SIZE, cy, cx + SLOT_SIZE + 1,
                        cy + SLOT_SIZE, 0xFFFFFFFF);
            }
            var slot = findSlot(cell.slotIndex());
            if (slot != null && slot.count() > 0) {
                var stack = liveStack(cell.slotIndex());
                if (!stack.isEmpty()) {
                    graphics.item(stack, cx + 4, cy + 4);
                    String countText = slot.count() > 1 ? String.valueOf(slot.count()) : "";
                    graphics.itemDecorations(font, stack, cx + 4, cy + 4, countText);
                } else {
                    graphics.text(font, Component.literal(String.valueOf(slot.count())),
                            cx + 4, cy + 8, 0xFFFFFFFF);
                }
                if (snapshot != null && snapshot.lockedSlots().contains(cell.slotIndex())) {
                    graphics.text(font, Component.literal("锁").withStyle(ChatFormatting.YELLOW),
                            cx + 2, cy + 2, 0xFFFFFF55);
                }
            }
        }

        int detailX = left + 9 * SLOT_STEP + 14;
        int detailWidth = Math.max(120, panelLeft() + panelWidth() - detailX);
        int dy = GRID_TOP;
        if (snapshot == null) {
            graphics.text(font, label("loading"), detailX, dy, 0xFFDDDDDD);
        } else if (!snapshot.available()) {
            graphics.textWithWordWrap(font, label("backpack_unavailable"), detailX, dy,
                    detailWidth, 0xFFFF8888, true);
        } else {
            if (snapshot.busy()) {
                graphics.textWithWordWrap(font, label("backpack_busy"), detailX, dy,
                        detailWidth, 0xFFFFFF55, true);
                dy += 22;
            }
            var slot = findSlot(selectedSlot);
            if (slot == null || slot.count() <= 0) {
                graphics.textWithWordWrap(font, label("backpack_hint"), detailX, dy,
                        detailWidth, 0xFFDDDDDD, true);
            } else {
                var item = findItem(slot.key());
                String name = item == null ? slot.key() : item.name();
                graphics.text(font, Component.literal(name), detailX, dy, 0xFFFFFFFF);
                dy += 12;
                if (item != null) {
                    graphics.text(font, Component.literal(item.itemId()), detailX, dy, 0xFFAAAAAA);
                    dy += 12;
                    String stats = "本格: " + slot.count() + "  总计: " + item.count()
                            + "  已锁: " + item.protectedCount();
                    graphics.text(font, Component.literal(stats), detailX, dy, 0xFFDDDDDD);
                    dy += 12;
                }
                if (slot.maxDurability() > 0) {
                    graphics.text(font, Component.literal("耐久: " + slot.remainingDurability()
                            + " / " + slot.maxDurability()), detailX, dy, 0xFFDDDDDD);
                    dy += 12;
                }
                Set<String> sources = snapshot.lockSources()
                        .getOrDefault(selectedSlot, Set.of());
                String lockText = sources.isEmpty()
                        ? "状态: 未锁定"
                        : "状态: 已锁定 (" + String.join("、", sources) + ")";
                graphics.textWithWordWrap(font, Component.literal(lockText), detailX, dy,
                        detailWidth, sources.isEmpty() ? 0xFFAAAAAA : 0xFF55FF55, true);
                dy += 24;
                if (slot.boxContents() != null) {
                    String boxText = slot.boxContents().isEmpty()
                            ? "潜影盒：空盒"
                            : "潜影盒：内含 " + slot.boxContents().size() + " 种物品";
                    graphics.text(font, Component.literal(boxText), detailX, dy, 0xFFDDDDDD);
                }
            }
        }

        if (feedback != null) {
            graphics.text(font, feedback, left + 160, footerY() + 6,
                    feedbackError ? 0xFFFF8888 : 0xFFAAFFAA);
        }
    }
}
