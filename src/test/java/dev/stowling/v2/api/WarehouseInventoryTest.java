package dev.stowling.v2.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.v2.model.AreaBounds;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class WarehouseInventoryTest {
    @Test
    void warehouseFilterCountsOverlappingDoubleChestAndPointStockOnceAndExcludesOtherDimensions() {
        var id = UUID.randomUUID();
        var area = new WarehouseInventory.Area("warehouse:" + id, "仓库 · 石材", "world", List.of(
                new AreaBounds(1, 64, 0, 3, 64, 0), new AreaBounds(4, 64, 0, 4, 64, 0),
                new AreaBounds(8, 64, 0, 8, 64, 0)));
        var inventory = new WarehouseInventory("READY", "", "world", Instant.EPOCH, List.of(
                stock("world", 12, 3, 4), stock("world", 4, 1), stock("world", 7, 7, 8),
                stock("world", 64, 5), stock("other", 64, 8)), List.of(area));
        String filter = "inventory:warehouse%3A" + id + "::0:";
        var gson = V2Json.gson();
        var page = gson.toJsonTree(WebViews.inventory(inventory, filter)).getAsJsonObject();
        assertEquals(area.id(), page.getAsJsonArray("areas").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals(3, page.get("containerCount").getAsInt());
        assertEquals(23, page.getAsJsonArray("rows").get(0).getAsJsonObject().get("total").getAsInt());
        var details = gson.toJsonTree(WebViews.inventory(inventory, filter + "minecraft%3Astone")).getAsJsonObject();
        assertEquals(3, details.getAsJsonArray("locations").size());
    }

    private static WarehouseInventory.Container stock(String dimension, int count, int... xs) {
        var positions = java.util.Arrays.stream(xs).mapToObj(x -> new BlockPosition(x, 64, 0)).toList();
        var stone = new WarehouseInventory.Entry("minecraft:stone", "minecraft:stone", "石头", count, 0, 64);
        return new WarehouseInventory.Container(dimension + xs[0], "箱子", dimension, positions,
                null, 27 * xs.length, 1, 0, 0, 0, List.of(stone));
    }
}
