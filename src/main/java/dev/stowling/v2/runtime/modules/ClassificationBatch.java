package dev.stowling.v2.runtime.modules;

import dev.stowling.backpack.BackpackModule;
import java.util.List;
import java.util.Map;

/** Read planning inventory without taking ownership. Claim again from live slots when a delivery batch starts. */
public record ClassificationBatch(Map<String, Integer> items, List<BackpackModule.Box> boxes) {
    public static ClassificationBatch inspect(TaskExecutionContext context) {
        var inventory = context.inventory();
        synchronized (inventory) {
            inventory.observe();
            var contents = inventory.backpackContents().orElseThrow(() -> new IllegalStateException("等待完整背包栏位同步"));
            return new ClassificationBatch(contents.unlockedItems(),
                    contents.boxes().stream().filter(box -> !box.locked()).toList());
        }
    }

    public static ClassificationBatch claim(TaskExecutionContext context) {
        var inventory = context.inventory();
        synchronized (inventory) {
            var batch = inspect(context);
            var account = context.workspace().inventoryAccount();
            account.beginCollection(java.util.Set.of());
            inventory.claimAllUnprotectedForCollection(account);
            return batch;
        }
    }
}
