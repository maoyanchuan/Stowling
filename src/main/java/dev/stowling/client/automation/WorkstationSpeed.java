package dev.stowling.client.automation;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.network.chat.Component;
import dev.stowling.Stowling;

public record WorkstationSpeed(int interval, int batches) {
    static WorkstationSpeed current = new WorkstationSpeed(2, 16);

    public WorkstationSpeed {
        if (interval < 1 || interval > 60 || batches < 1 || batches > 256)
            throw new IllegalArgumentException("制作间隔须为 1–60 刻，每轮批数须为 1–256");
    }

    public static void register() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("stowling-workstation.properties");
        if (Files.isRegularFile(path)) {
            var properties = new Properties();
            try (var reader = Files.newBufferedReader(path)) {
                properties.load(reader);
                current = new WorkstationSpeed(Integer.parseInt(properties.getProperty("interval")),
                        Integer.parseInt(properties.getProperty("batches")));
            } catch (IOException | IllegalArgumentException e) {
                Stowling.LOGGER.warn("无法读取工作站速度设置", e);
            }
        }
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                ClientCommands.literal("stowling-craftspeed").executes(context -> {
                    context.getSource().sendFeedback(Component.literal(current.description()));
                    return 1;
                }).then(ClientCommands.argument("间隔", IntegerArgumentType.integer(1, 60))
                        .then(ClientCommands.argument("批数", IntegerArgumentType.integer(1, 256)).executes(context -> {
                            var speed = new WorkstationSpeed(IntegerArgumentType.getInteger(context, "间隔"),
                                    IntegerArgumentType.getInteger(context, "批数"));
                            var temporary = path.resolveSibling(path.getFileName() + ".tmp");
                            try {
                                Files.writeString(temporary, "interval=" + speed.interval + "\nbatches=" + speed.batches + "\n");
                                Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                                current = speed;
                                context.getSource().sendFeedback(Component.literal(speed.description()));
                                return 1;
                            } catch (IOException e) {
                                context.getSource().sendError(Component.literal("保存工作站速度失败：" + e.getMessage()));
                                return 0;
                            }
                        })))));
    }

    private String description() {
        return "工作站制作间隔 " + interval + " 刻，每轮最多 " + batches + " 批";
    }
}
