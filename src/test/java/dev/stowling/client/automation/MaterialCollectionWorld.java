package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.DroppedItemObserverPort;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PlayerInventorySlot;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.client.interaction.MinecraftClientActionScheduler;
import dev.stowling.domain.BlockPosition;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.cache.RobotWarehouseCache;
import dev.stowling.v2.config.StorageSettingsStore;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.modules.StandardTaskModuleFactories;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import java.io.IOException;
import java.lang.classfile.Attributes;
import java.lang.classfile.ClassFile;
import java.lang.invoke.MethodType;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;
import sun.misc.Unsafe;

/** Physical slots and game-action receipts. The task, scans, warehouse and accounting run normally. */
final class MaterialCollectionWorld {
    static final BlockPosition SOURCE = at(2), SAMPLE = at(1), OUTSIDE = at(9),
            DELIVERY = at(12), SUPPLY = at(14), SITE = at(18);
    private static final String DIMENSION = "minecraft:overworld";
    final SimpleContainer backpack = new SimpleContainer(36);
    final Map<BlockPosition, SimpleContainer> containers = new LinkedHashMap<>();
    record Visit(BlockPosition at, boolean withdrawal, Map<String, Integer> offered) {}
    final List<Visit> visits = new ArrayList<>();
    final List<BlockPosition> reads = new ArrayList<>();
    final List<BlockPosition> opens = new ArrayList<>();
    final Menus menus = new Menus();
    final class Menus implements MinecraftStorageSession.Access {
        private Object displayed;
        public Object menu() { return displayed; }
        public boolean valid(ContainerTarget target, Object menu) {
            return menu != null && menu == displayed && menu == containers.get(target.position());
        }
        public void close(Object menu) { if (displayed == menu) displayed = null; }
        void open(ContainerTarget target) {
            opens.add(target.position());
            displayed = containers.get(target.position());
        }
    }
    // A stopped or uncertain receipt can confirm part of a single transfer.
    record Fault(BlockPosition at, boolean withdrawal, int confirmed, int unknown, boolean awaitCancel) {}
    Fault fault;
    boolean awaitingCancel;
    boolean receiptReleased;
    int placements, recoveries;
    private ItemStack shell;

    // These two final game adapters have concrete types at their call sites. Bind their names
    // to the fixture actions in a private loader. All other project classes use their original bytes.
    static final class GameFixture extends ClassLoader implements InvocationInterceptor {
        GameFixture() { super(MaterialCollectionWorld.class.getClassLoader()); }

        @Override
        protected synchronized Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
            if (!name.startsWith("dev.stowling.")) return super.loadClass(name, resolve);
            Class<?> loaded = findLoadedClass(name);
            if (loaded == null) {
                byte[] bytes;
                try (var stream = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                    if (stream == null) throw new ClassNotFoundException(name);
                    bytes = stream.readAllBytes();
                } catch (IOException e) {
                    throw new ClassNotFoundException(name, e);
                }
                if (name.equals(MinecraftStorageAccess.class.getName())) {
                    bytes = adapter(bytes, StorageActions.class);
                } else if (name.equals(MinecraftShulkerOperations.class.getName())) {
                    bytes = adapter(bytes, BoxActions.class);
                }
                loaded = defineClass(name, bytes, 0, bytes.length);
            }
            if (resolve) resolveClass(loaded);
            return loaded;
        }

        private ExtensionContext.Store store(ExtensionContext context) {
            return context.getStore(ExtensionContext.Namespace.create(GameFixture.class));
        }

        @Override
        public void interceptBeforeEachMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            var suite = loadClass(context.getRequiredTestClass().getName());
            var constructor = suite.getDeclaredConstructor();
            constructor.setAccessible(true);
            var scenario = constructor.newInstance();
            var directory = suite.getDeclaredField("directory");
            directory.setAccessible(true);
            directory.set(scenario, ((MaterialCollectionAcceptanceTest) context.getRequiredTestInstance()).directory);
            store(context).put("scenario", scenario);
            invoke(invocation, call, context);
        }

        @Override
        public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            invoke(invocation, call, context);
        }

        @Override
        public void interceptTestTemplateMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            invoke(invocation, call, context);
        }

        private void invoke(Invocation<Void> invocation, ReflectiveInvocationContext<Method> call,
                ExtensionContext context) throws Throwable {
            var original = call.getExecutable();
            var scenario = store(context).get("scenario", Object.class);
            var method = scenario.getClass().getDeclaredMethod(original.getName(), original.getParameterTypes());
            method.setAccessible(true);
            invocation.skip();
            try {
                method.invoke(scenario, call.getArguments().toArray());
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }

        // Only the forwarding constructor is generated. The actions themselves are ordinary Java.
        private static byte[] adapter(byte[] original, Class<?> actions) {
            var format = ClassFile.of();
            var model = format.parse(original);
            var parent = actions.describeConstable().orElseThrow();
            var params = actions.getDeclaredConstructors()[0].getParameterTypes();
            var ctor = MethodType.methodType(void.class, params).describeConstable().orElseThrow();
            return format.build(model.thisClass().asSymbol(), type -> {
                type.withSuperclass(parent).withFlags(ClassFile.ACC_PUBLIC | ClassFile.ACC_SUPER);
                model.findAttribute(Attributes.nestMembers()).ifPresent(type::with);
                model.findAttribute(Attributes.innerClasses()).ifPresent(type::with);
                type.withMethodBody("<init>", ctor, ClassFile.ACC_PUBLIC, code -> {
                    code.aload(0);
                    for (int i = 0; i < params.length; i++) code.aload(i + 1);
                    code.invokespecial(parent, "<init>", ctor).return_();
                });
            });
        }
    }

    static BlockPosition at(int x) { return new BlockPosition(x, 64, 0); }

    void chest(BlockPosition at, ItemStack... stacks) {
        var chest = new SimpleContainer(27);
        for (var stack : stacks) assertTrue(chest.addItem(stack.copy()).isEmpty());
        containers.put(at, chest);
    }

    TaskRunManager manager(Path directory) {
        return manager(directory, dev.stowling.v2.runtime.modules.PickupScan.UNAVAILABLE);
    }

    TaskRunManager manager(Path directory, dev.stowling.v2.runtime.modules.PickupScan scan) {
        var client = client();
        if (scan != dev.stowling.v2.runtime.modules.PickupScan.UNAVAILABLE) {
            set(client.player, Entity.class, "position", scan.playerPosition());
        }
        var regions = new MinecraftContainerRegionScanner(client, new MinecraftClientActionScheduler(client));
        var nav = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) { return NavigationStatus.ARRIVED; }
            public NavigationStatus status(BlockPosition p) { return NavigationStatus.ARRIVED; }
            public boolean isWithinInteractionRange(BlockPosition p) { return true; }
            public void cancel() {}
            public StopOutcome requestStop() { return StopOutcome.CLEAN; }
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var registry = new TaskModuleRuntimeRegistry(nav, new Observer(this), regions, ports.containerTransfers(),
                ports.containerWithdrawals(), ports.categoryZones(), StandardTaskModuleFactories.create());

        registry.setPickupScan(scan);
        // The normal warehouse constructor resolves the Fabric game directory before a world exists.
        var warehouse = allocate(MinecraftWarehouseManagement.class);
        set(warehouse, MinecraftWarehouseManagement.class, "minecraft", client);
        Supplier<WarehouseInventory> noHistory = () -> null;
        set(warehouse, MinecraftWarehouseManagement.class, "history", noHistory);
        set(warehouse, MinecraftWarehouseManagement.class, "material", noHistory);
        set(warehouse, MinecraftWarehouseManagement.class, "display", noHistory);
        set(warehouse, MinecraftWarehouseManagement.class, "robotBoxes",
                new RobotWarehouseCache(directory.resolve("warehouse.json")));
        var containersPort = new MinecraftContainerModule(client);
        registry.setStorageAutomation(new MinecraftStorageAutomation(client, new StorageSettingsStore(), regions,
                warehouse, containersPort, new MinecraftShulkerOperations(client, containersPort)));
        return new TaskRunManager(nav, registry);
    }

    private PlayerInventorySnapshot snapshot() {
        var slots = new ArrayList<PlayerInventorySlot>();
        for (int i = 0; i < backpack.getContainerSize(); i++) {
            var s = backpack.getItem(i);
            slots.add(s.isEmpty() ? PlayerInventorySlot.empty(i) : new PlayerInventorySlot(i,
                    MinecraftItemIdentity.key(s), MinecraftItemIdentity.base(s), s.getCount(),
                    s.getMaxStackSize(), List.of(), 0, 0, MinecraftDroppedItemObserver.boxContents(s)));
        }
        return new PlayerInventorySnapshot(counts(backpack), Map.of(), Map.of(), slots);
    }

    static Map<String, Integer> counts(SimpleContainer container) {
        var counts = new LinkedHashMap<String, Integer>();
        for (var s : container.getItems()) {
            if (!s.isEmpty()) counts.merge(MinecraftItemIdentity.key(s), s.getCount(), Integer::sum);
        }
        return counts;
    }

    private record Observer(MaterialCollectionWorld world) implements DroppedItemObserverPort {
        public List<DroppedItem> observe(BlockPosition center, int radius) { return List.of(); }
        public List<DroppedItem> observe(RegionDefinition region) { return List.of(); }
        public Optional<PlayerInventorySnapshot> playerInventorySnapshot() { return Optional.of(world.snapshot()); }
    }

    private Minecraft client() {
        var client = allocate(Minecraft.class);
        set(client, Minecraft.class, "gameThread", Thread.currentThread());
        var level = allocate(TestLevel.class);
        level.world = this;
        set(level, Level.class, "dimension", Level.OVERWORLD);
        set(level, ClientLevel.class, "chunkSource", allocate(LoadedChunks.class));
        client.level = level;
        client.player = allocate(LocalPlayer.class);
        var inventory = allocate(Inventory.class);
        set(inventory, Inventory.class, "items", backpack.getItems());
        set(client.player, Player.class, "inventory", inventory);
        set(client.player, Entity.class, "position", Vec3.ZERO);
        return client;
    }

    private static final class TestLevel extends ClientLevel {
        private MaterialCollectionWorld world;

        private TestLevel() { super(null, null, Level.OVERWORLD, null, 0, 0, null, false, 0L, 0); }
        @Override public int getMinY() { return -64; }
        @Override public int getMaxY() { return 319; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }
        @Override public BlockState getBlockState(BlockPos pos) {
            var point = new BlockPosition(pos.getX(), pos.getY(), pos.getZ());
            return (world.containers.containsKey(point) ? Blocks.BARREL : Blocks.AIR).defaultBlockState();
        }
    }

    private static final class LoadedChunks extends ClientChunkCache {
        private LoadedChunks() { super(null, 0); }
        @Override public boolean hasChunk(int x, int z) { return true; }
    }

    private static <T> T allocate(Class<T> type) {
        try {
            var field = Unsafe.class.getDeclaredField("theUnsafe");
            field.setAccessible(true);
            return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError("Cannot construct " + type, e);
        }
    }

    private static void set(Object target, Class<?> owner, String name, Object value) {
        try {
            var field = owner.getDeclaredField(name);
            field.setAccessible(true);
            field.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(owner.getName() + "." + name, e);
        }
    }

    static class StorageActions extends Access {
        StorageActions(Minecraft client, TaskExecutionContext context, ContainerTarget target,
                Map<String, Integer> items, MinecraftStorageAccess.Operation operation,
                Function<List<ItemStack>, Map<String, Integer>> plan, MinecraftContainerModule.StorageConfirmation confirm,
                Runnable warehouseConfirmation, MinecraftStorageSession session, CountedWithdrawalSlots counted,
                dev.stowling.v2.model.ContainerInteraction direct) {
            ((TestLevel) client.level).world.super(target, switch (operation) {
                case READ -> null;
                case WITHDRAW, WITHDRAW_HOTBAR_FIRST, DEPOSIT -> plan != null ? plan : stacks -> items;
                default -> throw new AssertionError(operation);
            }, client.player.getInventory(), operation.placement, confirm, session);
            assertNull(warehouseConfirmation);
            assertNull(counted);
            assertNull(direct);
        }
    }

    static class BoxActions {
        private final MaterialCollectionWorld world;
        private final MinecraftShulkerOperations.Control control;

        BoxActions(Minecraft minecraft, MinecraftContainerModule containers) {
            world = ((TestLevel) minecraft.level).world;
            control = new MinecraftShulkerOperations.Control(minecraft);
        }

        public MinecraftShulkerOperations.Control shulkerControl() { return control; }
        ShulkerOperationsPort forAccount(TaskExecutionContext context) {
            return world.shulkers(context);
        }
    }

    private class Access implements MinecraftContainerModule.StorageRequest {
        private final ContainerTarget target;
        private final Function<List<ItemStack>, Map<String, Integer>> plan;
        private final WithdrawalPlacement placement;
        private final Inventory inventory;
        private final MinecraftContainerModule.StorageConfirmation confirm;
        private final MinecraftStorageSession session;
        private boolean opened;
        private Map<String, Integer> offer;
        private final Map<String, Integer> moved = new LinkedHashMap<>();
        private boolean stopped;
        private TaskModuleResult result;

        Access(ContainerTarget target, Function<List<ItemStack>, Map<String, Integer>> plan,
                Inventory inventory, WithdrawalPlacement placement, MinecraftContainerModule.StorageConfirmation confirm,
                MinecraftStorageSession session) {
            this.target = target;
            this.plan = plan;
            this.placement = placement;
            this.inventory = inventory;
            this.confirm = confirm;
            this.session = session;
        }

        public ContainerTarget target() { return target; }
        public List<ItemStack> contents() {
            return containers.get(target.position()).getItems().stream().map(ItemStack::copy).toList();
        }
        public boolean hasFinalObservation() { return result != null && result.unconfirmed().isEmpty(); }
        public Map<String, Integer> transferred() { return Map.copyOf(moved); }
        public Map<String, Integer> remaining() {
            var left = new LinkedHashMap<String, Integer>();
            if (offer != null) offer.forEach((key, n) -> left.put(key, n - moved.getOrDefault(key, 0)));
            return left;
        }
        public TaskModuleResult start() { return tick(); }
        public void cancel() { stopped = true; }
        public boolean safeToStop() { return result != null; }

        public TaskModuleResult tick() {
            if (result != null) return result;
            boolean withdrawal = placement != null;
            var chest = Objects.requireNonNull(containers.get(target.position()), "没有该容器");
            if (!opened) {
                if (session != null) set(session, MinecraftStorageSession.class, "access", menus);
                if (session == null || session.begin(target) == null) menus.open(target);
                if (session != null) assertTrue(session.retain(target, target.type()));
                else menus.close(chest);
                opened = true;
            }
            if (plan == null) {
                reads.add(target.position());
                return result = TaskModuleResult.succeeded("已开箱");
            }
            if (offer == null) {
                offer = Map.copyOf(plan.apply(contents()));
                visits.add(new Visit(target.position(), withdrawal, offer));
            }
            var f = fault != null && fault.at().equals(target.position())
                    && fault.withdrawal() == withdrawal && !offer.isEmpty() ? fault : null;
            if (f != null && f.awaitCancel() && !stopped && !receiptReleased) {
                awaitingCancel = true;
                return TaskModuleResult.waiting("等待容器回执");
            }
            if (f != null) {
                assertEquals(1, offer.size());
                fault = null;
                awaitingCancel = false;
            }
            for (var entry : offer.entrySet()) {
                String key = entry.getKey();
                int n = f == null ? entry.getValue() : f.confirmed();
                assertTrue(n >= 0 && n <= entry.getValue());
                int actual = withdrawal ? withdraw(chest, inventory, key, n, placement) : move(backpack, chest, key, n);
                if (actual > 0) moved.put(key, actual);
            }
            if (confirm != null) confirm.accept(withdrawal, transferred());
            if (f != null && f.unknown() > 0) {
                assertTrue(f.confirmed() + f.unknown() <= offer.values().iterator().next());
                return result = TaskModuleResult.unconfirmed("现场数量待核实",
                        Map.of(offer.keySet().iterator().next(), f.unknown()));
            }
            return result = stopped ? TaskModuleResult.failed("已确认当前批次并停止") : TaskModuleResult.succeeded("已确认");
        }
    }

    private static int withdraw(SimpleContainer chest, Inventory inventory, String key, int wanted, WithdrawalPlacement placement) {
        var menu = ChestMenu.threeRows(0, inventory);
        int left = wanted;
        for (int i = 0; i < chest.getContainerSize() && left > 0; i++) {
            var stack = chest.getItem(i);
            if (stack.isEmpty() || !MinecraftItemIdentity.key(stack).equals(key)) continue;
            for (var to : MinecraftContainerInteractions.planWithdrawal(menu, inventory, stack, left, placement)) {
                assertTrue(menu.getSlot(to.menuSlot()).safeInsert(chest.removeItem(i, to.amount())).isEmpty());
                left -= to.amount();
            }
        }
        return wanted - left;
    }

    private static int move(SimpleContainer from, SimpleContainer to, String key, int wanted) {
        int left = wanted;
        for (int i = 0; i < from.getContainerSize() && left > 0; i++) {
            var stack = from.getItem(i);
            if (stack.isEmpty() || !MinecraftItemIdentity.key(stack).equals(key)) continue;
            int n = Math.min(stack.getCount(), left);
            int accepted = n - to.addItem(stack.copyWithCount(n)).getCount();
            from.removeItem(i, accepted);
            left -= accepted;
        }
        return wanted - left;
    }

    private ShulkerOperationsPort shulkers(TaskExecutionContext context) {
        return new ShulkerOperationsPort() {
            public SiteCheckResult checkPlacementAvailability(SiteCheckRequest r) {
                return new SiteCheckResult(Availability.AVAILABLE, null);
            }
            public CompletableFuture<PlaceResult> place(PlaceRequest r) {
                placements++;
                assertNull(shell, "必须先回收原盒");
                String key = r.boxes().getFirst();
                var item = new SimpleContainer(1);
                assertEquals(1, move(backpack, item, key, 1));
                shell = item.getItem(0);
                context.workspace().consumeDeposit("managed", Map.of(key, 1), Map.of());
                chest(SITE, MinecraftItemIdentity.contents(shell).nonEmptyItemCopyStream().toArray(ItemStack[]::new));
                var handle = new ShulkerHandle(UUID.randomUUID(), r.owner(), DIMENSION, SITE,
                        key, counts(containers.get(SITE)), null, false);
                var placed = new PlacedBox(key, new ContainerTarget(SITE, MinecraftItemIdentity.base(shell)), DIMENSION, handle);
                return CompletableFuture.completedFuture(new PlaceResult(PlaceStatus.PLACED, null,
                        List.of(placed), null, List.of()));
            }
            public CompletableFuture<RecoverResult> recover(RecoverRequest r) {
                recoveries++;
                var handle = r.handles().getFirst();
                assertEquals(SITE, handle.position());
                var contents = containers.remove(SITE);
                shell.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(contents.getItems()));
                String key = MinecraftItemIdentity.key(shell);
                assertTrue(backpack.addItem(shell).isEmpty());
                context.inventory().recordWithdrawn(context.workspace().inventoryAccount(), Map.of(key, 1));
                shell = null;
                var returned = new RecoveredBox(handle, key, counts(contents));
                return CompletableFuture.completedFuture(new RecoverResult(RecoverStatus.ALL_RECOVERED,
                        List.of(returned), null, null, List.of(), 0));
            }
        };
    }
}
