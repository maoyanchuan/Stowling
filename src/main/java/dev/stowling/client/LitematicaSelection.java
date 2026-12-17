package dev.stowling.client;

import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.v2.model.AreaBounds;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

/** Optional, read-only integration. Never link Litematica classes at client startup. */
final class LitematicaSelection {
    private LitematicaSelection() {}

    static AreaBounds read(Minecraft minecraft, ClientActionScheduler scheduler) {
        try {
            return scheduler.submit(() -> {
                if (minecraft.level == null || minecraft.player == null) {
                    throw new IllegalStateException("请先进入游戏世界，再读取投影选区。");
                }
                return currentSelection();
            }).get(3, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("读取投影选区已中断，请重试。", exception);
        } catch (TimeoutException exception) {
            throw new IllegalStateException("游戏未及时响应，请回到游戏后重试。", exception);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof IllegalStateException problem) throw problem;
            throw new IllegalStateException("无法读取投影选区，请手动填写坐标。", exception);
        }
    }

    private static AreaBounds currentSelection() {
        try {
            var data = Class.forName("fi.dy.masa.litematica.data.DataManager");
            var manager = data.getMethod("getSelectionManager").invoke(null);
            return readManager(manager);
        } catch (ReflectiveOperationException | LinkageError | SecurityException exception) {
            throw new IllegalStateException("当前投影版本无法读取选区，请手动填写坐标。", exception);
        }
    }

    static AreaBounds readManager(Object manager) throws ReflectiveOperationException {
        if (manager == null) throw new IllegalStateException("投影尚未就绪，请稍后重试。");
        Object selection = manager.getClass().getMethod("getCurrentSelection").invoke(manager);
        if (selection == null) throw new IllegalStateException("请先在投影中创建或打开选区。");
        Object box = selection.getClass().getMethod("getSelectedSubRegionBox").invoke(selection);
        if (box == null) throw new IllegalStateException("请先在投影中选中一个子选区。");
        Object first = box.getClass().getMethod("getPos1").invoke(box);
        Object second = box.getClass().getMethod("getPos2").invoke(box);
        if (first == null || second == null) throw new IllegalStateException("请先在投影中设置两个角点。");
        if (!(first instanceof BlockPos a) || !(second instanceof BlockPos b)) {
            throw new IllegalStateException("当前投影版本的角点格式不兼容，请手动填写坐标。");
        }
        return new AreaBounds(a.getX(), a.getY(), a.getZ(), b.getX(), b.getY(), b.getZ());
    }
}
