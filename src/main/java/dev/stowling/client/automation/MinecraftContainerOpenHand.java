package dev.stowling.client.automation;

import dev.stowling.automation.ContainerOpenHandPlan;
import net.minecraft.client.Minecraft;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;

/** Prepares an empty hand or pickaxe before a container interaction. */
final class MinecraftContainerOpenHand {
    enum Mode { TEMPORARY, READ_SESSION, ON_DEMAND }

    private final HandAccess access;
    private final Mode mode;
    private final boolean reselectOnUnsafe;
    private boolean reselected;
    private int borrowedHotbar = -1;
    private int original = -1;
    private int swapped = -1;
    private int settling;
    private boolean prepared;

    MinecraftContainerOpenHand(Minecraft minecraft) {
        this(minecraft, false);
    }

    MinecraftContainerOpenHand(Minecraft minecraft, boolean reusePrepared) {
        this(minecraft, reusePrepared ? Mode.READ_SESSION : Mode.TEMPORARY);
    }

    MinecraftContainerOpenHand(Minecraft minecraft, Mode mode) {
        this(new ClientHand(minecraft, mode == Mode.READ_SESSION ? minecraft.player : null), mode, false);
    }

    MinecraftContainerOpenHand(HandAccess access, boolean reusePrepared) {
        this(access, reusePrepared ? Mode.READ_SESSION : Mode.TEMPORARY, false);
    }

    MinecraftContainerOpenHand(HandAccess access, Mode mode, boolean reselectOnUnsafe) {
        this.reselectOnUnsafe = reselectOnUnsafe;
        this.access = access;
        this.mode = mode;
    }

    enum Preparation { READY, SWITCHING, FULL_INVENTORY }

    boolean prepare() {
        return prepare(false) == Preparation.READY;
    }

    Preparation prepare(boolean allowFullInventoryOpenFallback) {
        if (original >= 0) {
            if (!(mode == Mode.READ_SESSION && prepared) && ++settling < 4) return Preparation.SWITCHING;
            if (access.selectedSafe()) {
                if (mode == Mode.ON_DEMAND) {
                    original = -1;
                    settling = 0;
                }
                prepared = true;
                return Preparation.READY;
            }
            if (!reselectOnUnsafe || reselected) {
                throw new IllegalStateException("安全手持槽位尚未同步，已停止打开容器");
            }
            reselected = true;
            restore();
            settling = 0;
            prepared = false;
        }
        if (mode == Mode.ON_DEMAND && access.selectedSafe()) return Preparation.READY;
        original = access.selected();
        var safeSlots = access.safeSlots();
        int chosen = mode == Mode.ON_DEMAND
                ? ContainerOpenHandPlan.selectForClassification(safeSlots, access::pickaxe)
                : ContainerOpenHandPlan.select(original, safeSlots);
        if (chosen < 0) {
            original = -1;
            if (allowFullInventoryOpenFallback && access.fullWithoutSafeSlot()) {
                return Preparation.FULL_INVENTORY;
            }
            throw new IllegalStateException("打开容器需要一个空背包槽位或镐，避免误放任务物品");
        }
        if (chosen == original) {
            if (reselected) return Preparation.SWITCHING;
            prepared = true;
            return Preparation.READY;
        }
        if (chosen < 9) {
            access.select(chosen);
        } else {
            if (access.locked(original)) {
                int target = java.util.stream.IntStream.range(0, 9)
                        .filter(index -> !access.locked(index))
                        .findFirst().orElseThrow();
                access.select(target);
            }
            if (reselectOnUnsafe) borrowedHotbar = access.selected();
            access.swap(chosen);
            if (mode != Mode.ON_DEMAND) swapped = chosen;
        }
        return Preparation.SWITCHING;
    }

    void restore() {
        if (mode == Mode.ON_DEMAND) {
            original = -1;
            settling = 0;
            return;
        }
        if (original < 0 || !access.available()) return;
        if (swapped >= 0) {
            if (borrowedHotbar >= 0) access.select(borrowedHotbar);
            access.swap(swapped);
        }
        access.select(original);
        original = -1;
        swapped = -1;
        borrowedHotbar = -1;
        if (mode == Mode.READ_SESSION) {
            settling = 0;
            prepared = false;
        }
    }

    interface HandAccess {
        boolean available();

        int selected();

        boolean selectedSafe();

        boolean pickaxe(int index);

        boolean fullWithoutSafeSlot();

        boolean locked(int index);

        java.util.List<Boolean> safeSlots();

        void select(int index);

        void swap(int inventoryIndex);
    }

    record ClientHand(Minecraft minecraft,
            net.minecraft.client.player.LocalPlayer owner) implements HandAccess {
        @Override
        public boolean available() {
            return minecraft.player != null && minecraft.gameMode != null
                    && (owner == null || minecraft.player == owner);
        }

        @Override
        public int selected() {
            return minecraft.player.getInventory().getSelectedSlot();
        }

        @Override
        public boolean selectedSafe() {
            return safe(minecraft.player.getMainHandItem());
        }

        @Override
        public boolean pickaxe(int index) {
            return minecraft.player.getInventory().getItem(index).is(ItemTags.PICKAXES);
        }

        @Override
        public boolean fullWithoutSafeSlot() {
            return minecraft.player.getInventory().getNonEquipmentItems().stream()
                    .noneMatch(ClientHand::safe);
        }

        @Override
        public boolean locked(int index) {
            return MinecraftContainerInteractions.locked(index);
        }

        @Override
        public java.util.List<Boolean> safeSlots() {
            var slots = minecraft.player.getInventory().getNonEquipmentItems();
            boolean canSwap = java.util.stream.IntStream.range(0, 9)
                    .anyMatch(index -> !locked(index));
            return java.util.stream.IntStream.range(0, slots.size())
                    .mapToObj(index -> safe(slots.get(index)) && (index < 9
                            || !locked(index) && canSwap)).toList();
        }

        @Override
        public void select(int index) {
            if (selected() == index) return;
            minecraft.player.getInventory().setSelectedSlot(index);
            minecraft.player.connection.send(new ServerboundSetCarriedItemPacket(index));
        }

        @Override
        public void swap(int inventoryIndex) {
            var menu = minecraft.player.containerMenu;
            int source = MinecraftContainerInteractions.slots(menu, true).stream()
                    .filter(index -> menu.getSlot(index).getContainerSlot() == inventoryIndex)
                    .findFirst().orElseThrow();
            MinecraftContainerInteractions.click(minecraft, menu, source, selected(),
                    ContainerInput.SWAP);
        }

        private static boolean safe(ItemStack stack) {
            return stack.isEmpty() || stack.is(ItemTags.PICKAXES);
        }
    }
}
