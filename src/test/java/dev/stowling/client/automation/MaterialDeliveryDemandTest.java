package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskProgress;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MaterialDeliveryDemandTest {
    @Test
    void stockPaysDownDemandAndOnlyNewDeliveriesCountAfterEachInspection() {
        var target = new BlockPosition(1, 64, 1);
        String anvil = "minecraft:anvil";
        var progress = new TaskProgress();
        var demand = new MaterialDeliveryDemand(Map.of(anvil, 100), progress);
        demand.begin(target);
        demand.credit(anvil, 40);
        assertEquals(Map.of(anvil, 60), demand.remaining());
        assertTrue(progress.deliveredTo(target).isEmpty());

        progress.recordDelivery(target, Map.of(anvil, 25));
        assertTrue(demand.creditNewDeliveries(demand::credit));
        assertFalse(demand.creditNewDeliveries(demand::credit));
        assertEquals(Map.of(anvil, 35), demand.remaining());
        assertEquals(Map.of(anvil, 25), progress.deliveredTo(target));

        var resumed = new MaterialDeliveryDemand(Map.of(anvil, 100), progress);
        resumed.begin(target);
        resumed.credit(anvil, 65);
        assertFalse(resumed.creditNewDeliveries(resumed::credit));
        assertEquals(demand.remaining(), resumed.remaining());
    }
}
