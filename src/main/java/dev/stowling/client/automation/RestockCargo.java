package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ShulkerOperationsPort.PlacedBox;
import dev.stowling.v2.model.CraftRestockResult.Destinations;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;

/** Only confirmed physical moves change ownership, including a partially completed batch. */
final class RestockCargo {
    static final class Box {
        final ContainerTarget origin;
        final boolean loan;
        final Map<String,Integer> contents;
        String key;
        PlacedBox placed;
        int packed;
        boolean reused;
        boolean held;

        Box(ContainerTarget origin, String key, Map<String,Integer> contents, boolean loan) {
            this.origin = origin;
            this.key = key;
            this.contents = new LinkedHashMap<>(contents);
            this.loan = loan;
        }
    }

    record Origin(ContainerTarget source, String key) {}
    final Map<Origin,Integer> raw = new LinkedHashMap<>();
    final Map<String,Integer> products = new LinkedHashMap<>();
    final Map<String,Integer> returns = new LinkedHashMap<>();
    final List<Box> boxes = new ArrayList<>();
    final Map<RestockPacking.Loan,Box> loans = new LinkedHashMap<>();

    /** Loose slots still usable after reserving the primary delivery, including partial stacks. */
    static final class LooseRoom {
        int slots;
        final Map<String,Integer> slack = new HashMap<>();

        LooseRoom(RestockStock stock, String item, int limit, int allowed, int reserved) {
            for (var stack : stock.stacks()) {
                if (stack.count() < stack.limit()) slack.merge(stack.key(),stack.limit()-stack.count(),Integer::sum);
            }
            int existing = Math.min(allowed,slack.getOrDefault(item,0));
            int needed = Math.max(0,reserved-existing);
            int opened = Math.ceilDiv(needed,limit);
            slots = Math.max(0,(allowed-existing)/limit-opened);
            slack.put(item,allowed-reserved-slots*limit);
        }

        int capacity(String key, int limit) { return slots*limit + slack.getOrDefault(key,0); }

        void received(String key, int count, int limit) {
            int space = slack.getOrDefault(key,0);
            int opened = Math.ceilDiv(Math.max(0,count-space),limit);
            slots-=opened;
            slack.put(key,space + opened*limit - count);
        }
    }

    static final class Routed {
        final Map<String,Integer> target = new LinkedHashMap<>();
        final Map<String,Integer> sources = new LinkedHashMap<>();
        final Map<String,Integer> overflow = new LinkedHashMap<>();
        final Map<String,Integer> inventory = new LinkedHashMap<>();

        Destinations result() {
            // Keep the retired destination empty in new results without changing historical records.
            return new Destinations(target, Map.of(), overflow, inventory, sources);
        }
    }

    static <K> void add(Map<K,Integer> map, K key, int change) {
        if (change == 0) return;
        int n = Math.addExact(map.getOrDefault(key,0),change);
        if (n < 0) throw new IllegalStateException("确认数量超出本轮库存 " + key);
        if (n == 0) map.remove(key);
        else map.put(key,n);
    }

    private static <K> int use(Map<K,Integer> map, K key, int need) {
        int n = Math.min(need,map.getOrDefault(key,0));
        add(map,key,-n);
        return need-n;
    }

    void settleCraft(RestockCraftBatches.Batch batch, CraftingExecutionResult receipt) {
        receipt.products().forEach((k,n) -> add(products,k,Math.toIntExact(n)));
        receipt.byproducts().forEach((k,n) -> add(returns,k,Math.toIntExact(n)));
        receipt.consumed().forEach((key,count) -> {
            int n = Math.toIntExact(count);
            int rawDemand = (int)Math.min(count, batch.withdraw().getOrDefault(key,0));
            for (var origin : List.copyOf(raw.keySet())) if (origin.key().equals(key)) {
                int left = use(raw,origin,rawDemand);
                n -= rawDemand-left;
                rawDemand = left;
            }
            n = use(products,key,n);
            n = use(returns,key,n);
            if (n != 0) throw new IllegalStateException("实际消耗与本轮原料账不符 " + key);
        });
    }
}

