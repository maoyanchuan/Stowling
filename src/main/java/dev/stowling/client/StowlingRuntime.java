package dev.stowling.client;

import dev.stowling.Stowling;
import dev.stowling.client.interaction.MinecraftClientActionScheduler;
import dev.stowling.client.menu.MenuLitematicaSnapshot;
import dev.stowling.control.InventoryInfo;
import dev.stowling.control.InventoryItemInfo;
import dev.stowling.persistence.SqliteInventoryRepository;
import dev.stowling.persistence.StoredInventorySnapshot;
import dev.stowling.persistence.StowlingDatabase;
import dev.stowling.v2.api.V2ControlServer;
import dev.stowling.v2.api.WebPanel;
import dev.stowling.v2.config.StartupConfiguration;
import dev.stowling.v2.control.V2ControlService;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AreaBounds;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

public final class StowlingRuntime implements AutoCloseable {
    private final WebPanel panel;
    private final V2ControlService controls;
    private final Supplier<AreaBounds> litematicaReader;
    private final List<String> startupIssues;
    private final ClientShutdownSequence shutdownSequence;

    StowlingRuntime(
            V2ControlService controls, WebPanel panel,
            Supplier<AreaBounds> litematicaReader,
            List<StartupConfiguration.Issue> issues,
            List<ClientShutdownSequence.ShutdownStep> shutdownSteps
    ) {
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
            return new StowlingRuntime(null, panel, null,
                    configuration.issues(), List.of(httpShutdown(panel)));
        }
        var configs = configuration.configs();
        var storageSettings = configuration.storageSettings();

        StowlingDatabase database = new StowlingDatabase(
                configDirectory.resolve("stowling.db")
        );
        database.ensureMigrated();
        SqliteInventoryRepository inventories = new SqliteInventoryRepository(database);

        var service = new V2ControlServiceImpl(configs, () -> inventory(inventories), storageSettings);
        service.setItemIcons(model -> dev.stowling.client.automation.ItemIconService.SHARED.request(model).join());
        service.materialHistory().configure(configDirectory.resolve("stowling-material-history.json"),
                () -> dev.stowling.client.automation.MaterialCatalog.currentScope(minecraft));
        var scheduler = new MinecraftClientActionScheduler(minecraft);
        Supplier<AreaBounds> litematicaReader = FabricLoader.getInstance().isModLoaded("litematica")
                ? () -> LitematicaSelection.read(minecraft, scheduler) : null;
        var panel = new WebPanel(configDirectory, (port, auth) -> {
            var server = V2ControlServer.loopback(service, port, auth);
            if (litematicaReader != null) {
                server.setLitematicaSelection(litematicaReader);
            }
            return server;
        });
        return new StowlingRuntime(service, panel, litematicaReader,
                configuration.issues(), List.of(httpShutdown(panel)));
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

    @Override
    public void close() {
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
