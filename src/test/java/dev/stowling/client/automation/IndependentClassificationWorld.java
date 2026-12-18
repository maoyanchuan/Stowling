package dev.stowling.client.automation;

import static dev.stowling.client.automation.MaterialCollectionWorld.at;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.client.interaction.MinecraftClientActionScheduler;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.DirectBlockIdCategoryRule;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.config.StorageSettingsStore;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.TaskAnomalyLog;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.modules.*;
import java.nio.file.Path;
import java.time.Clock;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Predicate;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Adds classification markers, a physical double chest and observable movement to the slot fixture. */
final class IndependentClassificationWorld {
    static final BlockPosition LEFT = at(2), RIGHT = at(3), SECOND = at(4),
            BIN = at(10), NEXT = at(11), PARTIAL = at(12), EMPTY = at(13),
            ROBOT = at(14), OVERFLOW = at(15), START = at(0);
    static final String DIMENSION = "minecraft:overworld";
    final MaterialCollectionWorld game = new MaterialCollectionWorld();
    final Set<BlockPosition> blocked = new HashSet<>();
    final List<BlockPosition> arrivals = new ArrayList<>();
    BlockPosition position = START;
    java.util.function.BiPredicate<BlockPosition, BlockPosition> inReach = BlockPosition::equals;
    final List<ShulkerOperationsPort.PlaceRequest> placements = new ArrayList<>();
    final Map<BlockPosition, ShulkerOperationsPort.PlaceResult> placementFailures = new HashMap<>();
    final List<ShulkerOperationsPort.RecoverRequest> recoveries = new ArrayList<>();
    private final TaskAnomalyLog anomalies;
    final RegionDefinition source = new RegionDefinition(UUID.randomUUID(), "待分类", 2, 64, 0, 4, 64, 0);
    final Map<UUID, CoordinatePoint> points = new LinkedHashMap<>();
    final Map<UUID, RegionDefinition> regions = new LinkedHashMap<>();
    final Map<UUID, CoordinateCatalog.Warehouse> warehouses = new LinkedHashMap<>();
    final Map<String, String> parameters = new LinkedHashMap<>();
    final List<CategoryBindingDefinition> bindings = new ArrayList<>();
    final Map<UUID, CategoryZoneDefinition> zones = new LinkedHashMap<>();
    final TaskModuleRuntimeRegistry registry;
    final TaskRunManager manager;
    private final Minecraft view;
    private final MinecraftWarehouseManagement warehouse;
    private final MinecraftContainerModule containers;
    private final MinecraftShulkerOperations shulkers;
    private final Map<BlockPos, BlockState> markers = new HashMap<>();
    CategoryZoneDefinition zone;
    TaskStep step;
    TaskExecutionContext context;
    TaskCleanupPolicy cleanup = TaskCleanupPolicy.DEFAULT;

    IndependentClassificationWorld(Path directory) throws ReflectiveOperationException {
        var original = field(game.manager(directory), "registry", TaskModuleRuntimeRegistry.class);
        var storage = original.storageAutomation();
        warehouse = field(storage, "warehouses", MinecraftWarehouseManagement.class);
        containers = field(storage, "containerAccess", MinecraftContainerModule.class);
        shulkers = field(storage, "shulkers", MinecraftShulkerOperations.class);
        // The existing game-action adapter owns its client. The scan view shares its physical slots.
        var makeClient = MaterialCollectionWorld.class.getDeclaredMethod("client");
        makeClient.setAccessible(true);
        view = (Minecraft) makeClient.invoke(game);
        var allocate = MaterialCollectionWorld.class.getDeclaredMethod("allocate", Class.class);
        allocate.setAccessible(true);
        var level = (ScanLevel) allocate.invoke(null, ScanLevel.class);
        var dimension = Level.class.getDeclaredField("dimension");
        dimension.setAccessible(true);
        dimension.set(level, Level.OVERWORLD);
        level.chunks = view.level.getChunkSource();
        level.world = this;
        view.level = level;
        var regions = new MinecraftContainerRegionScanner(view, new MinecraftClientActionScheduler(view));
        // The fixture player has no physics state. Navigation only needs to publish its arrival position.
        var playerPosition = Entity.class.getDeclaredField("position");
        playerPosition.setAccessible(true);
        var nav = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) {
                if (blocked.contains(p)) return NavigationStatus.FAILED;
                if (!position.equals(p)) arrivals.add(p);
                position = p;
                try {
                    playerPosition.set(view.player, new Vec3(p.x() + 0.5, p.y(), p.z() + 0.5));
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
                return NavigationStatus.ARRIVED;
            }
            public NavigationStatus startInteraction(BlockPosition p, AreaBounds area) { return start(p); }
            public NavigationStatus status(BlockPosition p) { return start(p); }
            public boolean isWithinInteractionRange(BlockPosition p) { return inReach.test(position, p); }
            public dev.stowling.schedule.StopOutcome requestStop() { return dev.stowling.schedule.StopOutcome.CLEAN; }
            public void cancel() {}
        };
        registry = new TaskModuleRuntimeRegistry(nav, original.droppedItems(), regions, original.containerTransfers(),
                original.containerWithdrawals(), original.categoryZones(), StandardTaskModuleFactories.create());
        registry.setStorageAutomation(new MinecraftStorageAutomation(view, new StorageSettingsStore(), regions,
                warehouse, containers, shulkers));
        manager = new TaskRunManager(nav, registry);
        anomalies = field(manager, "anomalies", TaskAnomalyLog.class);
        game.chest(LEFT);
        game.chest(BIN);
    }

    private static <T> T field(Object owner, String name, Class<T> type) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return type.cast(field.get(owner));
    }

    private static final class ScanLevel extends ClientLevel {
        private IndependentClassificationWorld world;
        private ClientChunkCache chunks;
        private ScanLevel() { super(null, null, Level.OVERWORLD, null, 0, 0, null, false, 0L, 0); }
        @Override public int getMinY() { return -64; }
        @Override public int getMaxY() { return 319; }
        @Override public ClientChunkCache getChunkSource() { return chunks; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }
        @Override public <T extends Entity> List<T> getEntities(EntityTypeTest<Entity, T> types,
                AABB box, Predicate<? super T> filter) { return List.of(); }
        @Override public BlockState getBlockState(BlockPos pos) {
            var p = new BlockPosition(pos.getX(), pos.getY(), pos.getZ());
            if (p.equals(LEFT) || p.equals(RIGHT)) {
                return Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH)
                        .setValue(ChestBlock.TYPE, p.equals(LEFT) ? ChestType.LEFT : ChestType.RIGHT);
            }
            if (world.game.containers.containsKey(p)) return Blocks.BARREL.defaultBlockState();
            return world.markers.getOrDefault(pos, Blocks.AIR.defaultBlockState());
        }
    }

    void bind(BlockPosition bin, BlockState sample, StoragePolicy policy) {
        bindings.add(binding(bin, sample, policy));
    }

    CategoryBindingDefinition binding(BlockPosition bin, BlockState sample, StoragePolicy policy) {
        var marker = new BlockPos(bin.x(), bin.y() + 1, bin.z());
        markers.put(marker, sample);
        var markerArea = new AreaBounds(marker.getX(), marker.getY(), marker.getZ(),
                marker.getX(), marker.getY(), marker.getZ());
        var storage = new AreaBounds(bin.x(), bin.y(), bin.z(), bin.x(), bin.y(), bin.z());
        return new CategoryBindingDefinition(UUID.randomUUID(), markerArea, storage,
                DirectBlockIdCategoryRule.ID, List.of(), List.of(), null, policy);
    }

    String point(BlockPosition p) {
        var point = new CoordinatePoint(UUID.randomUUID(), "箱 " + p.x(), p.x(), p.y(), p.z());
        points.put(point.id(), point);
        return "coordinate:" + point.id();
    }

    void configure(boolean preprocess) {
        zone = zones.isEmpty() ? new CategoryZoneDefinition(UUID.randomUUID(), "分类区", bindings)
                : zones.values().iterator().next();
        parameters.put(ConfigValidator.CACHE_LOCATION_REF, "region:" + source.id());
        var availableZones = zones.isEmpty() ? Map.of(zone.id(), zone) : zones;
        if (zones.isEmpty()) parameters.put(ContainerCacheRefresh.TARGET_REFS, "[\"category-zone:" + zone.id() + "\"]");
        parameters.put("sourceBoxPreprocessingEnabled", Boolean.toString(preprocess));
        step = TaskStep.action(UUID.randomUUID(), AutoClassifyDefinition.CLASSIFICATION_MODULE, parameters);
        var workspace = new TaskRunWorkspace();
        workspace.configureCleanup(cleanup);
        workspace.configureClassificationTask(true);
        regions.put(source.id(), source);
        workspace.configureAnomalies(anomalies, zone.id(), "分类", UUID.randomUUID(), DIMENSION, Clock.systemUTC());
        context = new TaskExecutionContext(registry.navigation(), registry.droppedItems(), registry.containerRegions(),
                registry.containerTransfers(), registry.containerWithdrawals(), registry.containerInspections(),
                registry.categoryMarkerCache(), registry.foodConsumption(), registry.categoryZones(), points,
                regions, availableZones, workspace, registry.inventory(),
                registry.storageAutomation(), warehouses);
    }

    TaskModuleExecutor delivery(WarehouseDelivery.Request request) {
        var workspace = new TaskRunWorkspace();
        workspace.configureCleanup(cleanup);
        regions.put(source.id(), source);
        workspace.configureAnomalies(anomalies, UUID.randomUUID(), "配送", UUID.randomUUID(), DIMENSION, Clock.systemUTC());
        context = new TaskExecutionContext(registry.navigation(), registry.droppedItems(), registry.containerRegions(),
                registry.containerTransfers(), registry.containerWithdrawals(), registry.containerInspections(),
                registry.categoryMarkerCache(), registry.foodConsumption(), registry.categoryZones(), points,
                regions, zones, workspace, registry.inventory(), registry.storageAutomation(), warehouses);
        return new WarehouseDelivery(view, context, request, warehouse, containers, shulkers.forAccount(context),
                target -> MinecraftStorageAutomation.constraints(context.shulkerPolicy(), DIMENSION, target,
                        null, null, Set.of(), Set.of()));
    }

    TaskModuleExecutor classification(boolean preprocess) {
        configure(preprocess);
        var port = shulkers.forAccount(context);
        var observed = new ShulkerOperationsPort() {
            public SiteCheckResult checkPlacementAvailability(SiteCheckRequest r) {
                return port.checkPlacementAvailability(r);
            }
            public CompletionStage<PlaceResult> place(PlaceRequest r) {
                placements.add(r);
                var failure = placementFailures.get(r.constraints().anchor());
                if (failure != null) return CompletableFuture.completedFuture(failure);
                return port.place(r);
            }
            public CompletionStage<RecoverResult> recover(RecoverRequest r) {
                recoveries.add(r);
                return port.recover(r);
            }
        };
        return new IndependentClassification(view, context, step,
                ClassificationRouting.fromParameters(step.parameters()), warehouse, containers, observed,
                target -> MinecraftStorageAutomation.constraints(context.shulkerPolicy(), DIMENSION, target,
                        null, null, Set.of(), Set.of()));
    }
}
