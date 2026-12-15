package dev.stowling.client.automation;

import dev.stowling.automation.WorkstationInteractionPort;
import dev.stowling.automation.WorkstationInteractionRequest;
import dev.stowling.automation.WorkstationInteractionResult;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationInteractionResult.State;
import dev.stowling.automation.WorkstationType;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerButtonClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.StonecutterMenu;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

public final class MinecraftWorkstationInteraction implements WorkstationInteractionPort {
    private final Minecraft client;
    private final Supplier<Set<Integer>> locks;
    // The player has one open menu, including the interval before the open-screen packet arrives.
    private static Visit active;

    public MinecraftWorkstationInteraction(Minecraft client, Supplier<Set<Integer>> locks) {
        this.client = client;
        this.locks = locks;
    }

    @Override
    public Batch start(WorkstationInteractionRequest request) {
        var visit = new Visit(request);
        visit.open();
        return visit;
    }

    public static void menuOpened(AbstractContainerMenu menu) {
        if (active == null) return;
        if (active.end != null) active = null;
        else active.bind(menu);
    }

    private final class Visit implements Batch, WorkstationBurst.Sender {
        private final WorkstationInteractionRequest request;
        private final BlockPos pos;
        private final LocalPlayer player = client.player;
        private final ClientLevel level = client.level;
        private final boolean stonecutting;
        private final String station;
        private final WorkstationRecipeGuard recipes;
        private AbstractContainerMenu menu;
        private WorkbenchInteraction work;
        private StonecutterInteraction cutter;
        private long deadline;
        private WorkstationInteractionResult end;

        Visit(WorkstationInteractionRequest request) {
            this.request = request;
            stonecutting = request.type() == WorkstationType.STONECUTTER;
            station = stonecutting ? "切石机" : "工作台";
            recipes = player == null || level == null ? null : new WorkstationRecipeGuard(request,
                    player.getRecipeBook().getCollections(), level.recipeAccess(), SlotDisplayContext.fromLevel(level));
            var p = request.position();
            pos = new BlockPos(p.x(), p.y(), p.z());
        }

        private String siteFailure() {
            if (player == null || level == null || player != client.player || level != client.level
                    || client.gameMode == null) return "工作站所在世界或玩家已切换";
            if (!recipes.valid(player.getRecipeBook().getCollections(), level.recipeAccess()))
                return "制作期间当前配方已变化或无法核对";
            if (!request.dimension().equals(level.dimension().identifier().toString())) return "目标维度不匹配";
            if (!player.isWithinBlockInteractionRange(pos, 0)) return "当前位置够不到" + station;
            if (!level.getBlockState(pos).is(stonecutting ? Blocks.STONECUTTER : Blocks.CRAFTING_TABLE)) {
                return "目标方块不是" + station;
            }
            return null;
        }

        void open() {
            if (active != null && active.end != null && (active.player != player || active.level != level
                    || active.player.tickCount >= active.deadline)) active = null;
            String failure;
            if (active != null) failure = "已有工作站批次在执行";
            else failure = siteFailure();
            if (failure == null) {
                if (!player.containerMenu.getCarried().isEmpty()) failure = "打开" + station + "前鼠标上已有物品";
                else if (player.containerMenu != player.inventoryMenu || client.gui.screen() != null) {
                    failure = "请先结束当前界面操作";
                } else if (player.isSecondaryUseActive()) failure = "潜行中无法正常打开" + station;
            }
            if (failure != null) {
                finish(State.FAILED, failure);
                return;
            }
            active = this;
            deadline = (long) player.tickCount + WorkbenchInteraction.TIMEOUT_TICKS;
            var hit = new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false);
            if (!client.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit).consumesAction()) {
                finish(State.FAILED, station + "打开请求未被接受");
            }
        }

        void bind(AbstractContainerMenu opened) {
            if (menu == null && player.tickCount >= deadline) {
                finish(State.FAILED, "等待" + station + "打开超时");
                return;
            }
            if (menu == null && stonecutting && opened instanceof StonecutterMenu stone) {
                menu = stone;
                cutter = new StonecutterInteraction(request, stone, player.getInventory(), locks,
                        SlotDisplayContext.fromLevel(level), () -> player.tickCount, this::click,
                        this::select);
                cutter.production(this);
            } else if (menu == null && !stonecutting && opened instanceof CraftingMenu table) {
                menu = table;
                work = new WorkbenchInteraction(request, table, player.getInventory(), locks,
                        () -> player.tickCount, this::click);
                work.production(this, WorkbenchBookFill.forPlayer(player, table, request));
            } else finish(State.FAILED, station + "界面已被替换");
        }

        @Override
        public void select(int option) {
            player.connection.send(new ServerboundContainerButtonClickPacket(menu.containerId, option));
        }

        @Override
        public void click(int slot, int button, ContainerInput input, boolean finalClick) {
            player.connection.send(new ServerboundContainerClickPacket(menu.containerId, finalClick ? -1 : menu.getStateId(),
                    (short) slot, (byte) button, input, new Int2ObjectOpenHashMap<>(), HashedStack.EMPTY));
        }

        private void click(int slot, int button, ContainerInput input) {
            // A stale state ID asks vanilla to send the complete authoritative menu after the
            // click. No local prediction: only the observed server response advances the batch.
            click(slot, button, input, true);
        }

        @Override
        public WorkstationInteractionResult poll() {
            if (end != null) return end;
            String failure = siteFailure();
            if (failure != null) return finish(State.FAILED, failure);
            if (menu == null) {
                if (player.tickCount >= deadline) return finish(State.FAILED, "等待" + station + "打开超时");
                if (client.gui.screen() != null || player.containerMenu != player.inventoryMenu) {
                    return finish(State.FAILED, station + "打开过程被其他界面打断");
                }
                return initial(State.PENDING, "等待" + station + "打开");
            }
            if (player.containerMenu != menu || !(client.gui.screen() instanceof AbstractContainerScreen<?> screen)
                    || screen.getMenu() != menu) return finish(State.FAILED, station + "已关闭或被替换");
            var receipt = stonecutting ? cutter.poll() : work.poll();
            if (receipt.state() != State.PENDING) {
                finish(receipt.state(), receipt.reason());
                if (receipt.state() == State.SUCCEEDED) player.closeContainer();
            }
            return receipt;
        }

        @Override
        public WorkstationInteractionResult cancel() {
            // Open-screen packets carry no block position. Drain an already sent open before
            // another visit can mistake that reply for a different table's menu.
            if (end == null && active == this && menu == null) {
                end = initial(State.CANCELLED, "已取消，等待已经发出的开台请求结束");
                return end;
            }
            return finish(State.CANCELLED, "已取消工作站操作");
        }

        private WorkstationInteractionResult finish(State state, String reason) {
            if (end == null) {
                if (cutter != null) end = cutter.stop(state, reason);
                else end = work == null ? initial(state, reason) : work.stop(state, reason);
                if (active == this) active = null;
            }
            return end;
        }

        private WorkstationInteractionResult initial(State state, String reason) {
            List<Residue> residues = List.of();
            if (player != null && !player.containerMenu.getCarried().isEmpty()) {
                var cursor = player.containerMenu.getCarried();
                residues = List.of(new Residue(Residue.CURSOR, MinecraftItemIdentity.key(cursor), cursor.getCount()));
            }
            return new WorkstationInteractionResult(state, reason, request.requestedCrafts(), 0,
                    request.requestedCrafts(), 0, Map.of(), Map.of(), Map.of(), residues);
        }
    }
}
