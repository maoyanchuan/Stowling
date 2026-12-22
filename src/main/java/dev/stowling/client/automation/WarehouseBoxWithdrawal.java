package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.Availability;
import dev.stowling.automation.ShulkerOperationsPort.PlaceRequest;
import dev.stowling.automation.ShulkerOperationsPort.PlaceResult;
import dev.stowling.automation.ShulkerOperationsPort.PlaceStatus;
import dev.stowling.automation.ShulkerOperationsPort.PlacedBox;
import dev.stowling.automation.ShulkerOperationsPort.PlacementConstraints;
import dev.stowling.automation.ShulkerOperationsPort.PlacementMode;
import dev.stowling.automation.ShulkerOperationsPort.RecoverRequest;
import dev.stowling.automation.ShulkerOperationsPort.RecoverResult;
import dev.stowling.automation.ShulkerOperationsPort.RecoverStatus;
import dev.stowling.automation.ShulkerOperationsPort.SiteCheckRequest;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.runtime.modules.ContainerInteractionReceipt;
import dev.stowling.v2.runtime.modules.ContainerTransferVisit;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.WarehouseModule;
import dev.stowling.v2.runtime.modules.WarehouseVisit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

/** One source box remains borrowed until its recovered identity is confirmed back at the source. */
final class WarehouseBoxWithdrawal implements TaskModuleExecutor {
    private enum Phase { BORROW, PLACE, TAKE, RECOVER, RETURN }

    private final TaskExecutionContext context;
    private final ContainerTarget source;
    private final String key;
    private final ContainerInteraction request;
    private final Map<String, Integer> demand;
    private final ShulkerOperationsPort shulkers;
    private final Supplier<PlacementConstraints> sites;
    private final BooleanSupplier sameWorld;
    private final WarehouseModule.BoxInteraction boxes;
    private final Function<ContainerTarget, ? extends ContainerTransferVisit> take;
    private Phase phase = Phase.BORROW;
    private WarehouseVisit visit;
    private PlacementConstraints constraints;
    private CompletableFuture<PlaceResult> placement;
    private CompletableFuture<RecoverResult> recovery;
    private PlacedBox placed;
    private String returnKey;
    private ContainerTransferVisit materialAccess;
    private Map<String, Integer> moved = Map.of();
    private Map<String, Integer> unknown = Map.of();
    private boolean stopping;
    private String reason = "";
    private TaskModuleResult terminal;

    WarehouseBoxWithdrawal(TaskExecutionContext context, ContainerTarget source, String key,
            WarehouseModule.Item item, int wanted, ShulkerOperationsPort shulkers,
            Supplier<PlacementConstraints> sites, BooleanSupplier sameWorld, WarehouseModule.BoxInteraction boxes,
            Function<ContainerTarget, ? extends ContainerTransferVisit> take) {
        this(context, source, key, Map.of(item.itemId(), wanted), shulkers, sites, sameWorld, boxes, take);
    }

    WarehouseBoxWithdrawal(TaskExecutionContext context, ContainerTarget source, String key,
            Map<String, Integer> demand, ShulkerOperationsPort shulkers,
            Supplier<PlacementConstraints> sites, BooleanSupplier sameWorld, WarehouseModule.BoxInteraction boxes,
            Function<ContainerTarget, ? extends ContainerTransferVisit> take) {
        this.context = context;
        this.source = source;
        this.key = key;
        this.demand = Map.copyOf(demand);
        this.request = new ContainerInteraction(ContainerInteraction.Operation.WITHDRAW,
                ResourceReference.output("storage"), demand.size() == 1 ? demand.keySet().iterator().next() : "",
                demand.values().stream().mapToInt(Integer::intValue).sum(), WithdrawalPlacement.CARGO);
        this.shulkers = shulkers;
        this.sites = sites;
        this.sameWorld = sameWorld;
        this.boxes = boxes;
        this.take = take;
    }

    public TaskModuleResult start() { return tick(); }

    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (!sameWorld.getAsBoolean()) return interrupted("已离开来源仓库所在世界，请核对现场");
        try {
            return switch (phase) {
                case BORROW -> borrow();
                case PLACE -> place();
                case TAKE -> takeMaterials();
                case RECOVER -> recover();
                case RETURN -> returnToSource();
            };
        } catch (RuntimeException failure) {
            return interrupted("仓库拆盒中断，请核对现场：" + failure.getMessage());
        }
    }

    private TaskModuleResult borrow() {
        if (visit == null) {
            if (stopping) return finish(true, "已在借盒前停止");
            visit = new WarehouseVisit(context.navigation(), source, () -> {
                constraints = sites.get();
                if (shulkers.checkPlacementAvailability(new SiteCheckRequest(constraints)).status()
                        == Availability.UNAVAILABLE) return WarehouseVisit.declined("来源箱附近没有可用放盒位置");
                return boxes.borrow(context, source, key);
            });
        }
        var result = visit.tick();
        if (pending(result)) return result;
        if (!result.unconfirmed().isEmpty()) return finish(false, "借盒数量未确认：" + result.message(), result.unconfirmed());
        if (result.state() != TaskModuleState.SUCCEEDED) return finish(true, result.message());
        visit = null;
        returnKey = key;
        phase = stopping ? Phase.RETURN : Phase.PLACE;
        return TaskModuleResult.running("已确认借出来源盒");
    }

    private TaskModuleResult interrupted(String message) {
        if (phase == Phase.TAKE && materialAccess != null) {
            moved = Map.copyOf(materialAccess.transferred());
            if (materialAccess instanceof MinecraftContainerModule.StorageRequest access) {
                unknown = access.remaining().entrySet().stream().filter(entry -> entry.getValue() > 0)
                        .collect(java.util.stream.Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue));
            } else {
                var atRisk = new java.util.LinkedHashMap<>(demand);
                moved.forEach((item, count) -> atRisk.computeIfPresent(dev.stowling.automation.ItemIdentity.base(item),
                        (id, n) -> n > count ? n - count : null));
                unknown = Map.copyOf(atRisk);
            }
        }
        return finish(false, message);
    }

    private TaskModuleResult place() {
        if (placement == null) {
            if (stopping) {
                phase = Phase.RETURN;
                return TaskModuleResult.running("取消取料，归还借盒");
            }
            placement = shulkers.place(new PlaceRequest(context.workspace().inventoryAccount().ownerId(),
                    PlacementMode.TEMPORARY, List.of(key), constraints)).toCompletableFuture();
        }
        if (!placement.isDone()) return TaskModuleResult.waiting("等待放盒确认");
        var result = placement.join();
        if (result.unconfirmed() != null || result.status() == PlaceStatus.UNCONFIRMED) {
            return finish(false, "放盒位置待核对：" + result.unconfirmed());
        }
        if (result.placed().isEmpty()) {
            reason = "放盒未完成";
            phase = Phase.RETURN;
        } else {
            placed = result.placed().getFirst();
            phase = stopping ? Phase.RECOVER : Phase.TAKE;
        }
        return TaskModuleResult.running("已核对放盒结果");
    }

    private TaskModuleResult takeMaterials() {
        if (visit == null) {
            if (stopping) {
                phase = Phase.RECOVER;
                return TaskModuleResult.running("取消取料，回收来源盒");
            }
            visit = new WarehouseVisit(context.navigation(), placed.target(), () -> {
                materialAccess = take.apply(placed.target());
                return materialAccess;
            });
        }
        var result = visit.tick();
        if (pending(result)) return result;
        if (materialAccess != null) moved = Map.copyOf(materialAccess.transferred());
        unknown = result.unconfirmed();
        if (!unknown.isEmpty()) return finish(false, "盒内取料数量待核对，已保留临时盒登记");
        if (result.state() != TaskModuleState.SUCCEEDED || moved.isEmpty()) reason = "本盒可取数量不足：" + result.message();
        visit = null;
        phase = Phase.RECOVER;
        return TaskModuleResult.running("已核对盒内取料");
    }

    private TaskModuleResult recover() {
        if (recovery == null) {
            recovery = shulkers.recover(new RecoverRequest(List.of(placed.handle()),
                    context.shulkerPolicy().excludeLockedSlots())).toCompletableFuture();
        }
        if (!recovery.isDone()) return TaskModuleResult.waiting("等待回收来源盒");
        var result = recovery.join();
        if (result.status() != RecoverStatus.ALL_RECOVERED || result.recoveredItems().size() != 1) {
            return finish(false, "来源盒未确认回收到可用背包格：" + result.status());
        }
        var box = result.recoveredItems().getFirst();
        if (!box.handle().handleId().equals(placed.handle().handleId())) return finish(false, "回收盒登记不符");
        returnKey = box.actualBoxItemKey();
        context.inventory().observe();
        boolean found = context.inventory().backpackContents().stream().flatMap(pack -> pack.boxes().stream())
                .anyMatch(carried -> !carried.locked() && carried.key().equals(returnKey)
                        && carried.contents().filter(box.contents()::equals).isPresent());
        if (!found) return finish(false, "已回收，请核对背包中的盒子内容和锁定状态");
        phase = Phase.RETURN;
        return TaskModuleResult.running("已核对回收盒，准备归还原箱");
    }

    private TaskModuleResult returnToSource() {
        if (visit == null) visit = new WarehouseVisit(context.navigation(), source,
                () -> boxes.move(source, returnKey, false, WithdrawalPlacement.CARGO));
        var result = visit.tick();
        if (pending(result)) return result;
        if (!result.unconfirmed().isEmpty()) return finish(false, "归还原箱数量未确认：" + result.message(), result.unconfirmed());
        if (result.state() != TaskModuleState.SUCCEEDED) return finish(false, "归还原箱未完成：" + result.message());
        return finish(true, reason.isEmpty() ? "来源盒已归还" : reason);
    }

    private TaskModuleResult finish(boolean safe, String message) {
        return finish(safe, message, unknown);
    }

    private TaskModuleResult finish(boolean safe, String message, Map<String, Integer> unconfirmed) {
        var receipt = new ContainerInteractionReceipt(request, source, moved, unknown);
        if (!safe) message += "；来源箱 " + source.position()
                + (placed == null ? "" : "；临时盒位置 " + placed.target().position());
        terminal = new TaskModuleResult(safe ? TaskModuleState.SUCCEEDED : TaskModuleState.FAILED,
                message, unconfirmed, null, receipt);
        return terminal;
    }

    private static boolean pending(TaskModuleResult result) {
        return result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING;
    }

    public void requestStop() {
        stopping = true;
        if (visit != null && (phase == Phase.TAKE || phase == Phase.BORROW)) visit.requestStop();
    }

    public void cancel() { requestStop(); }
    public boolean safeToStop() { return terminal != null || phase == Phase.BORROW && visit == null; }
}
