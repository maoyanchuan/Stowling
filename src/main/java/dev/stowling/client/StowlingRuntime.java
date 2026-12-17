package dev.stowling.client;

import dev.stowling.v2.control.SyncVersionTracker.Domain;
import dev.stowling.client.automation.MinecraftContainerInteractions;
import baritone.api.BaritoneAPI;
import dev.stowling.Stowling;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.client.automation.ClientCraftingRecipes;
import dev.stowling.client.automation.MinecraftWorkstationInteraction;
import dev.stowling.client.automation.MinecraftCategoryZoneResolver;
import dev.stowling.client.automation.MinecraftShulkerOperations;
import dev.stowling.client.automation.MinecraftContainerModule;
import dev.stowling.client.automation.MinecraftContainerRegionScanner;
import dev.stowling.client.automation.ClientThreadNavigationPort;
import dev.stowling.client.automation.MinecraftDroppedItemObserver;
import dev.stowling.client.automation.MinecraftFoodConsumptionPort;
import dev.stowling.client.automation.MinecraftInventoryPickups;
import dev.stowling.client.interaction.BaritoneAutomationNavigation;
import dev.stowling.client.interaction.MinecraftClientActionScheduler;
import dev.stowling.client.interaction.MinecraftWorldObserver;
import dev.stowling.client.menu.MenuLitematicaSnapshot;
import dev.stowling.control.InventoryInfo;
import dev.stowling.control.InventoryItemInfo;
import dev.stowling.persistence.SqliteInventoryRepository;
import dev.stowling.persistence.StoredInventorySnapshot;
import dev.stowling.persistence.StowlingDatabase;
import dev.stowling.v2.api.V2ControlServer;
import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.cache.CategoryMarkerCacheStore;
import dev.stowling.v2.category.CategoryRuleRegistry;
import dev.stowling.v2.config.PlayerInventoryProtectionStore;
import dev.stowling.v2.config.StartupConfiguration;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.modules.CraftingModule;
import dev.stowling.v2.runtime.modules.StandardTaskModuleFactories;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

public final class StowlingRuntime implements AutoCloseable {
    private final TaskRunManager taskRuns;
    private final MinecraftShulkerOperations shulkers;
    private final Runnable observeWarehouse;
    private final WebPanel panel;
    private final V2ControlService controls;
    private final Supplier<AreaBounds> litematicaReader;
    private final List<String> startupIssues;
    private final ClientShutdownSequence shutdownSequence;

    StowlingRuntime(
            TaskRunManager taskRuns, MinecraftShulkerOperations shulkers,
            Runnable observeWarehouse, V2ControlService controls, WebPanel panel,
            Supplier<AreaBounds> litematicaReader,
            List<StartupConfiguration.Issue> issues,
            List<ClientShutdownSequence.ShutdownStep> shutdownSteps
    ) {
        this.taskRuns = taskRuns;
        this.shulkers = shulkers;
        this.observeWarehouse = observeWarehouse;
        this.panel = panel;
        this.controls = controls;
        this.litematicaReader = litematicaReader;
        this.startupIssues = issues.stream()
                .map(issue -> issue.file() + "：" + issue.detail())
                .toList();
        this.shutdownSequence = new ClientShutdownSequence(shutdownSteps);
    }

    public static StowlingRuntime start(Minecraft minecraft) throws IOException {
        Path configDirectory = FabricLoader.getInstance().getConfigDir();
        Files.createDirectories(configDirectory);
        var configuration = StartupConfiguration.load(configDirectory);
        if (!configuration.issues().isEmpty()) {
            var panel = new WebPanel(configDirectory, (port, auth) ->
                    V2ControlServer.recovery(configuration.issues(), port, auth));
            Stowling.LOGGER.warn("Stowling configuration requires repair. "
                    + "Enable the web panel in the in-game menu for details.");
            return new StowlingRuntime(null, null, () -> { }, null, panel, null,
                    configuration.issues(), List.of(httpShutdown(panel)));
        }
        var configs = configuration.configs();
        var storageSettings = configuration.storageSettings();

        StowlingDatabase database = new StowlingDatabase(
                configDirectory.resolve("stowling.db")
        );
        database.ensureMigrated();
        SqliteInventoryRepository inventories = new SqliteInventoryRepository(database);

        MinecraftClientActionScheduler scheduler = new MinecraftClientActionScheduler(
                minecraft
        );
        MinecraftWorldObserver worldObserver = new MinecraftWorldObserver(
                minecraft,
                scheduler
        );
        BaritoneAutomationNavigation navigation = new BaritoneAutomationNavigation(
                new dev.stowling.navigation.BaritoneNavigationService(
                        BaritoneAPI.getProvider()
                ),
                worldObserver
        );
        NavigationPort navigationPort = new ClientThreadNavigationPort(
                navigation,
                scheduler
        );
        MinecraftContainerRegionScanner containerScanner =
                new MinecraftContainerRegionScanner(minecraft, scheduler);
        CategoryMarkerCacheStore categoryMarkerCache =
                new CategoryMarkerCacheStore(configDirectory.resolve(
                        "stowling-category-marker-cache.json"
                ));
        var containers = new MinecraftContainerModule(minecraft);
        TaskModuleRuntimeRegistry moduleRuntime = new TaskModuleRuntimeRegistry(
                navigationPort,
                new MinecraftDroppedItemObserver(minecraft, scheduler),
                containerScanner,
                containers.deposits(scheduler),
                containers.withdrawals(scheduler),
                containers.inspections(scheduler),
                categoryMarkerCache,
                new MinecraftFoodConsumptionPort(minecraft, scheduler),
                new MinecraftCategoryZoneResolver(
                        minecraft,
                        scheduler,
                        containerScanner,
                        CategoryRuleRegistry.standard()
                ),
                StandardTaskModuleFactories.create(configs::recordRestockResult)
        );
        moduleRuntime.setPickupScan(new dev.stowling.client.automation.MinecraftPickupScan(minecraft));
        var protection = new PlayerInventoryProtectionStore(
                configDirectory.resolve("stowling-player-inventory.json"));
        moduleRuntime.inventory().configureProtection(protection.load(), protection::save);
        MinecraftContainerInteractions.configureLocks(
                moduleRuntime.inventory()::lockedSlots);
        var workstations = new MinecraftWorkstationInteraction(minecraft, moduleRuntime.inventory()::lockedSlots);
        moduleRuntime.setCrafting(new CraftingModule(new ClientCraftingRecipes(minecraft), navigationPort,
                moduleRuntime.inventory(), workstations,
                // An unseen component variant may override the base item's stack size.
                key -> key.equals(ItemIdentity.base(key)) ? moduleRuntime.foodConsumption().maxStackSize(key) : 1));
        TaskRunManager taskRuns = new TaskRunManager(
                navigationPort,
                moduleRuntime,
                worldObserver::observeWorld
        );
        taskRuns.materialHistory().configure(configDirectory.resolve("stowling-material-history.json"),
                () -> dev.stowling.client.automation.MaterialCatalog.currentScope(minecraft));
        Runnable warehouseChanged = () -> taskRuns.syncVersions().changed(Domain.WAREHOUSE);
        categoryMarkerCache.onChange(warehouseChanged);
        var warehouse = new dev.stowling.client.automation.ChestTrackerInventorySource(
                minecraft, scheduler, configs, storageSettings, categoryMarkerCache, taskRuns.syncVersions());
        var warehouses = new dev.stowling.client.automation.MinecraftWarehouseManagement(
                minecraft, warehouse, warehouse::getForMaterial, warehouse::getForDisplay);
        var shulkers = new MinecraftShulkerOperations(minecraft, containers);
        moduleRuntime.setStorageAutomation(
                new dev.stowling.client.automation.MinecraftStorageAutomation(
                        minecraft, storageSettings, containerScanner, warehouses, containers, shulkers));
        var versions = new java.util.TreeMap<String, String>();
        net.fabricmc.loader.api.FabricLoader.getInstance().getAllMods().forEach(mod ->
                versions.put(mod.getMetadata().getId(),
                        mod.getMetadata().getVersion().getFriendlyString()));
        versions.put("java", System.getProperty("java.version"));
        taskRuns.configureDiagnostics(versions, () -> storageSettings.read().settings());
        taskRuns.diagnostics().enableArchive(configDirectory.resolve("stowling-diagnostics"),
                versions.getOrDefault("stowling", "unknown"));
        V2ControlService service = new V2ControlServiceImpl(
                configs,
                taskRuns,
                () -> inventory(inventories),
                storageSettings,
                force -> warehouse.getForDisplay(force)
        ).withCategoryScanner(new dev.stowling.client.automation.MinecraftCategoryScan(
                minecraft, scheduler)::read, versions);

        Supplier<AreaBounds> litematicaReader = versions.containsKey("litematica")
                ? () -> LitematicaSelection.read(minecraft, scheduler) : null;
        var panel = new WebPanel(configDirectory, (port, auth) -> {
            var server = V2ControlServer.loopback(service, port, auth, taskRuns);
            if (litematicaReader != null) {
                server.setLitematicaSelection(litematicaReader);
            }
            return server;
        });
        var baritoneCleanup = new BaritoneClientCleanup(
                BaritoneAPI.getProvider().getPrimaryBaritone());
        var shutdownSteps = List.of(
                new ClientShutdownSequence.ShutdownStep("Baritone", baritoneCleanup::close),
                httpShutdown(panel));
        StowlingRuntime runtime = new StowlingRuntime(
                taskRuns, shulkers, warehouse::observeContext, service, panel,
                litematicaReader, configuration.issues(), shutdownSteps);
        MinecraftContainerInteractions.onContainerCacheChange(warehouseChanged);
        Stowling.LOGGER.info("Stowling movement runtime started");
        MinecraftInventoryPickups.setCollectionListener(taskRuns::receivedPickup);
        return runtime;
    }

    WebPanel webPanel() {
        return panel;
    }

    V2ControlService controls() {
        return controls;
    }

    public List<String> startupIssues() {
        return startupIssues;
    }

    public MenuLitematicaSnapshot readLitematicaSelection() {
        if (litematicaReader == null) {
            return MenuLitematicaSnapshot.unavailable(
                    startupIssues.isEmpty() ? "未安装投影模组。" : "请先修复启动配置。");
        }
        try {
            var area = litematicaReader.get();
            return MenuLitematicaSnapshot.selected(
                    area.firstX(), area.firstY(), area.firstZ(),
                    area.secondX(), area.secondY(), area.secondZ());
        } catch (RuntimeException | LinkageError exception) {
            if (exception instanceof IllegalStateException && exception.getMessage() != null
                    && !exception.getMessage().isBlank()) {
                return MenuLitematicaSnapshot.empty(true, exception.getMessage());
            }
            return MenuLitematicaSnapshot.empty(true, "无法读取投影选区，请手动填写坐标。");
        }
    }

    public void tick() {
        if (taskRuns != null) {
            var client = Minecraft.getInstance();
            taskRuns.diagnostics().clientTick(client.level != null && client.player != null
                    && !client.isPaused());
            observeWarehouse.run();
            shulkers.shulkerControl().tick();
            taskRuns.tick();
        }
    }

    @Override
    public void close() {
        MinecraftInventoryPickups.setCollectionListener(null);
        MinecraftContainerInteractions.onContainerCacheChange(null);
        if (taskRuns != null) {
            taskRuns.diagnostics().clientTick(false);
            taskRuns.cancelAll();
            taskRuns.diagnostics().closeArchive();
        }
        shutdownSequence.close();
    }

    private static ClientShutdownSequence.ShutdownStep httpShutdown(WebPanel panel) {
        return new ClientShutdownSequence.ShutdownStep("HTTP server", panel::close);
    }

    private static List<InventoryInfo> inventory(
            SqliteInventoryRepository inventories
    ) {
        return inventories.findAllSnapshots().stream()
                .map(StowlingRuntime::inventoryInfo)
                .toList();
    }

    private static InventoryInfo inventoryInfo(StoredInventorySnapshot stored) {
        var snapshot = stored.snapshot();
        return new InventoryInfo(
                snapshot.sourceId(),
                snapshot.containerId(),
                snapshot.dimension(),
                snapshot.capturedAt(),
                snapshot.freshness().name(),
                snapshot.items().stream()
                        .map(item -> new InventoryItemInfo(
                                item.itemId(),
                                item.count(),
                                item.kind().name()
                        ))
                        .toList()
        );
    }
}
