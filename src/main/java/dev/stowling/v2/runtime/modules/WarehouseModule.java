package dev.stowling.v2.runtime.modules;

import dev.stowling.automation.ContainerStockSnapshot;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.ContainerTransferState;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WithdrawalPlacement;
import dev.stowling.backpack.BackpackModule;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.ContainerInteraction;
import dev.stowling.v2.model.ContainerInteraction.Operation;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.ResourceType;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.Objects;
import java.util.function.Function;

/** Warehouse requests operate on an ordered, caller-approved range in the current dimension. */
public final class WarehouseModule {
    public record Item(String itemId, int count, int stackLimit) {
        public Item {
            if (itemId == null || !itemId.matches("[a-z0-9_.-]+:[a-z0-9/._-]+")
                    || count <= 0 || stackLimit <= 0) {
                throw new IllegalArgumentException("请提供物品 ID、正数数量和每组上限");
            }
        }
    }

    /** Packing pools empty boxes. A material list distinguishes their item IDs. */
    public enum ItemUse {
        STORAGE, CLASSIFIED_STORAGE, PACKING, MATERIAL;

        public WithdrawalPlacement withdrawalPlacement() {
            return this == PACKING ? WithdrawalPlacement.HOTBAR_FIRST : WithdrawalPlacement.CARGO;
        }

        public String requestId(String id) {
            return this != MATERIAL && ItemIdentity.isBox(id) ? "minecraft:shulker_box" : id;
        }

        public String stockId(String key) {
            if (ItemIdentity.isNamedLooseSelector(key)
                    || (this == PACKING || this == MATERIAL) && ItemIdentity.isBox(key) && !ItemIdentity.isEmptyBox(key)) {
                return null;
            }
            return requestId(ItemIdentity.base(key));
        }

        public boolean matches(String id, String key) {
            return requestId(id).equals(stockId(key));
        }

        /** Keep the exact keys for transport and settlement, even when the order groups them by ID. */
        public Map<String, Integer> depositItems(Map<String, Integer> unlocked, String id) {
            var eligible = new LinkedHashMap<String, Integer>();
            unlocked.forEach((key, count) -> {
                if (matches(id, key) || this == STORAGE && ItemIdentity.isNamedLooseSelector(key)
                        && id.equals(ItemIdentity.base(key))) {
                    eligible.put(key, count);
                }
            });
            return eligible;
        }

        int total(Map<String, Integer> items, String id) {
            return items.entrySet().stream().filter(entry -> matches(id, entry.getKey()))
                    .mapToInt(Map.Entry::getValue).sum();
        }
    }

    @FunctionalInterface
    public interface Interaction {
        TaskModuleExecutor open(ContainerTarget target, ContainerInteraction request, ItemUse use);
    }

    /** Best-effort OPEN supplies this visit's snapshot here; the stocktake commits it on success. */
    public interface StockRead extends TaskModuleExecutor {
        Optional<ContainerStockSnapshot> snapshot();
    }

    public record Candidate(ContainerTarget target, OptionalInt recordedCount,
            Optional<WarehouseStock.Capacity> recordedCapacity) {}

    /** Read-only status supplied by the storage policy that owns a candidate range. */
    public enum OrganizationStatus { UNKNOWN, NORMAL, NEEDS_WORK }

    @FunctionalInterface
    public interface OrganizationInspector {
        OrganizationStatus inspect(ContainerTarget target);
    }

    /** A generic warehouse selection request. It never moves or opens a container. */
    public record OrganizationSelectionRequest(List<ContainerTarget> candidates, boolean anomaliesOnly,
            List<AreaBounds> excludedReceiverAreas,
            ResourceReference emptyBoxRef, ResourceReference overflowRef,
            Set<BlockPosition> protectedPositions) {
        public OrganizationSelectionRequest {
            candidates = List.copyOf(candidates);
            excludedReceiverAreas = List.copyOf(excludedReceiverAreas);
            protectedPositions = Set.copyOf(protectedPositions);
        }

        public OrganizationSelectionRequest(List<ContainerTarget> candidates, boolean anomaliesOnly,
                List<AreaBounds> excludedReceiverAreas,
                ResourceReference emptyBoxRef, ResourceReference overflowRef) {
            this(candidates, anomaliesOnly, excludedReceiverAreas, emptyBoxRef, overflowRef, Set.of());
        }
    }

    public enum OrganizationReceiver { EMPTY_BOXES, OVERFLOW }

    public record OrganizationIssue(OrganizationReceiver receiver, String message) {}

    /** Results are physical, de-duplicated containers. Route is produced by global route planning. */
    public record OrganizationSelection(List<ContainerTarget> targets, List<ContainerTarget> checks,
            List<ContainerTarget> route, List<ContainerTarget> overflow, List<ContainerTarget> emptyBoxes,
            Set<BlockPosition> protectedPositions, int discovered, int selected,
            int normal, int unknown, List<OrganizationIssue> issues) {
        public OrganizationSelection {
            targets = List.copyOf(targets);
            checks = List.copyOf(checks);
            route = List.copyOf(route);
            overflow = List.copyOf(overflow);
            emptyBoxes = List.copyOf(emptyBoxes);
            protectedPositions = Set.copyOf(protectedPositions);
            issues = List.copyOf(issues);
        }

        /** Attach an order produced by the global route planner. */
        public OrganizationSelection withRoute(List<ContainerTarget> orderedRoute) {
            return new OrganizationSelection(targets, checks, orderedRoute, overflow, emptyBoxes,
                    protectedPositions, discovered, selected, normal, unknown, issues);
        }
    }

    public record Quantities(Map<String, Integer> confirmed, Map<String, Integer> remaining,
            Map<String, Integer> unconfirmed) {
        public Quantities {
            confirmed = Map.copyOf(confirmed);
            remaining = Map.copyOf(remaining);
            unconfirmed = Map.copyOf(unconfirmed);
        }
    }

    @FunctionalInterface
    public interface BoxInteraction {
        TaskModuleExecutor move(ContainerTarget target, String exactKey, boolean withdraw, WithdrawalPlacement placement);

        default TaskModuleExecutor borrow(TaskExecutionContext context, ContainerTarget target, String key) {
            context.inventory().observe();
            if (context.inventory().backpackContents().filter(pack -> pack.freeSlots() >= 1).isEmpty()) {
                return WarehouseVisit.declined("背包没有可用空格借盒");
            }
            return move(target, key, true, WithdrawalPlacement.HOTBAR_FIRST);
        }
    }

    public record StoredBox(String key, int count, Map<String, Integer> contents) {
        public StoredBox { contents = Map.copyOf(contents); }
    }

    public interface PackedStock {
        List<StoredBox> boxesAt(ContainerTarget source);
        TaskModuleExecutor unpack(ContainerTarget source, String key, Item item, int wanted, ItemUse use);

        default TaskModuleExecutor unpack(ContainerTarget source, String key, List<Item> demand, ItemUse use) {
            if (demand.size() != 1) throw new UnsupportedOperationException("当前仓库未提供同盒多物品取料");
            var item = demand.getFirst();
            return unpack(source, key, item, item.count(), use);
        }
    }

    /** Read the declared point, region or warehouse before applying transfer-specific exclusions. */
    public List<CacheLocations.Location> resolveRange(ResourceReference ref) {
        return CacheLocations.resolve(context, ref);
    }

    /** The first occurrence sets the position in the route. All overlapping references still apply. */
    public List<CacheLocations.Location> resolveRange(List<ResourceReference> refs) {
        var range = new LinkedHashMap<BlockPosition, CacheLocations.Location>();
        for (var ref : new LinkedHashSet<>(refs)) {
            for (var location : resolveRange(ref)) {
                range.merge(stock.position(location.target()), location, (first, other) -> {
                    var sources = new LinkedHashMap<>(first.sources());
                    sources.putAll(other.sources());
                    return new CacheLocations.Location(first.target(), sources);
                });
            }
        }
        return List.copyOf(range.values());
    }

    /**
     * Selects physical organization targets and receiver containers from an approved range.
     * This is a read-only warehouse decision and never moves or opens a container.
     */
    public OrganizationSelection selectOrganization(OrganizationSelectionRequest request) {
        var candidates = distinctTargets(request.candidates());
        var selected = new ArrayList<ContainerTarget>();
        var checks = new ArrayList<ContainerTarget>();
        var protectedPositions = new HashSet<BlockPosition>(request.protectedPositions());
        candidates.forEach(target -> protectedPositions.addAll(target.entrances()));
        int normal = 0;
        int unknown = 0;
        if (request.anomaliesOnly()) {
            for (var target : candidates) {
                var status = Objects.requireNonNull(organizationInspector.inspect(target), "仓库检查器未返回状态");
                switch (status) {
                    case UNKNOWN -> unknown++;
                    case NORMAL -> {
                        normal++;
                        if (stock.advice(target).checkBeforeRelying()) checks.add(target);
                    }
                    case NEEDS_WORK -> selected.add(target);
                }
            }
        } else {
            selected.addAll(candidates);
        }
        if (selected.isEmpty()) {
            return new OrganizationSelection(selected, checks, List.of(), List.of(), List.of(), protectedPositions,
                    candidates.size(), 0, normal, unknown, List.of());
        }

        var issues = new ArrayList<OrganizationIssue>();
        var empty = receivers(request.emptyBoxRef(), OrganizationReceiver.EMPTY_BOXES,
                protectedPositions, Set.of(), request.excludedReceiverAreas(), issues);
        var reserved = new HashSet<BlockPosition>();
        empty.forEach(target -> reserved.addAll(target.entrances()));
        var overflow = receivers(request.overflowRef(), OrganizationReceiver.OVERFLOW,
                protectedPositions, reserved, request.excludedReceiverAreas(), issues);
        return new OrganizationSelection(selected, checks, List.of(), overflow, empty, protectedPositions,
                candidates.size(), selected.size(), normal, unknown, issues);
    }

    private List<ContainerTarget> receivers(ResourceReference reference, OrganizationReceiver role,
            Set<BlockPosition> protectedPositions, Set<BlockPosition> reserved,
            List<AreaBounds> excludedAreas, List<OrganizationIssue> issues) {
        if (reference == null) return List.of();
        var scan = CacheLocations.scan(context, reference,
                ContainerContentsCategoryRule.CONTAINER_TYPES, 262144, true);
        if (!scan.succeeded()) {
            issues.add(new OrganizationIssue(role, scan.message()));
            return List.of();
        }
        var available = new ArrayList<ContainerTarget>();
        for (var target : scan.containers()) {
            boolean storage = ContainerContentsCategoryRule.CONTAINER_TYPES.contains(target.type())
                    && target.entrances().stream().noneMatch(p -> excludedAreas.stream().anyMatch(area -> area.contains(p)));
            if (!storage) {
                protectedPositions.addAll(target.entrances());
            } else if (target.entrances().stream().noneMatch(p -> protectedPositions.contains(p) || reserved.contains(p))) {
                available.add(target);
            }
        }
        if (available.isEmpty()) {
            issues.add(new OrganizationIssue(role, "没有独立可用的接收箱"));
        }
        return List.copyOf(available);
    }

    /** Exact surface keys. A null list requests all eligible cargo, an empty list requests nothing.
     * A null source uses the backpack alone. Only declared suppliers may lend additional shells.
     * Carried shells can be used for packing. Only unused cargo shells count as empty deliveries.
     * Exclusions apply independently to each role. Either entrance excludes the whole container.
     * Empty-only destinations may contain only this batch's confirmed deposits. Pass the
     * previous transfer's ownDeposits() for the same batch, never its unpacked cargo totals. */
    public record RangeDeposit(ResourceReference source, List<ResourceReference> destinations,
            List<ResourceReference> emptyBoxSources, AreaBounds packingArea, boolean refillExisting,
            RegionStorageMode defaultMode, boolean includeUnlocked, boolean depositRemainingEmptyBoxes,
            Map<String, Integer> items, Set<BlockPosition> excludedDestinations,
            Set<BlockPosition> excludedEmptyBoxSources, boolean requireEmptyContainers,
            Map<BlockPosition, Map<String, Integer>> priorOwnDeposits) {
        public RangeDeposit {
            if (requireEmptyContainers) refillExisting = false;
            destinations = List.copyOf(destinations);
            emptyBoxSources = List.copyOf(emptyBoxSources);
            excludedDestinations = Set.copyOf(excludedDestinations);
            excludedEmptyBoxSources = Set.copyOf(excludedEmptyBoxSources);
            var prior = new LinkedHashMap<BlockPosition, Map<String, Integer>>();
            priorOwnDeposits.forEach((position, counts) -> {
                var itemsAtPosition = Map.copyOf(counts);
                if (itemsAtPosition.entrySet().stream().anyMatch(e -> e.getKey().isBlank() || e.getValue() <= 0))
                    throw new IllegalArgumentException("已存实物记录需要准确的物品标识和正数数量");
                prior.put(position, itemsAtPosition);
            });
            priorOwnDeposits = Map.copyOf(prior);
            if (items != null) {
                items = Map.copyOf(items);
                for (var item : items.entrySet()) {
                    if (item.getKey().isBlank() || item.getValue() <= 0)
                        throw new IllegalArgumentException("请提供准确的物品标识和正数数量");
                    if (!depositRemainingEmptyBoxes && ItemIdentity.isEmptyBox(item.getKey()))
                        throw new IllegalArgumentException("清单包含空潜影盒，请开启剩余空盒存入");
                }
            }
            if (destinations.isEmpty()) throw new IllegalArgumentException("请选择存货目的地");
            Objects.requireNonNull(defaultMode);
            for (var refs : List.of(destinations, emptyBoxSources)) {
                for (var ref : refs) {
                    if (ref.type() != ResourceType.REGION && ref.type() != ResourceType.COORDINATE
                            && ref.type() != ResourceType.WAREHOUSE) {
                        throw new IllegalArgumentException("存货位置必须是坐标点、区域或仓库");
                    }
                }
            }
        }

        public RangeDeposit(ResourceReference source, List<ResourceReference> destinations,
                List<ResourceReference> emptyBoxSources, AreaBounds packingArea, boolean refillExisting,
                RegionStorageMode defaultMode, boolean includeUnlocked, boolean depositRemainingEmptyBoxes,
                Map<String, Integer> items, Set<BlockPosition> excludedDestinations,
                Set<BlockPosition> excludedEmptyBoxSources, boolean requireEmptyContainers) {
            this(source, destinations, emptyBoxSources, packingArea, refillExisting, defaultMode, includeUnlocked,
                    depositRemainingEmptyBoxes, items, excludedDestinations, excludedEmptyBoxSources,
                    requireEmptyContainers, Map.of());
        }

        public RangeDeposit(ResourceReference source, List<ResourceReference> destinations,
                List<ResourceReference> emptyBoxSources, AreaBounds packingArea, boolean refillExisting,
                RegionStorageMode defaultMode, boolean includeUnlocked, boolean depositRemainingEmptyBoxes,
                Map<String, Integer> items, Set<BlockPosition> excludedDestinations,
                Set<BlockPosition> excludedEmptyBoxSources) {
            this(source, destinations, emptyBoxSources, packingArea, refillExisting, defaultMode,
                    includeUnlocked, depositRemainingEmptyBoxes, items, excludedDestinations, excludedEmptyBoxSources, false);
        }

        public boolean allowsDestination(ContainerTarget target) {
            return allows(target, excludedDestinations);
        }

        public boolean allowsEmptyBoxSource(ContainerTarget target) {
            return allows(target, excludedEmptyBoxSources);
        }

        private static boolean allows(ContainerTarget target, Set<BlockPosition> excluded) {
            return excluded.isEmpty() || target.entrances().stream().noneMatch(excluded::contains);
        }

        public RangeDeposit(ResourceReference source, List<ResourceReference> destinations,
                List<ResourceReference> emptyBoxSources, AreaBounds packingArea, boolean refillExisting,
                RegionStorageMode defaultMode, boolean includeUnlocked, boolean depositRemainingEmptyBoxes,
                Map<String, Integer> items) {
            this(source, destinations, emptyBoxSources, packingArea, refillExisting, defaultMode,
                    includeUnlocked, depositRemainingEmptyBoxes, items, Set.of(), Set.of());
        }

        public RangeDeposit(ResourceReference source, List<ResourceReference> destinations,
                List<ResourceReference> emptyBoxSources, AreaBounds packingArea, boolean refillExisting,
                RegionStorageMode defaultMode, boolean includeUnlocked, boolean depositRemainingEmptyBoxes) {
            this(source, destinations, emptyBoxSources, packingArea, refillExisting, defaultMode,
                    includeUnlocked, depositRemainingEmptyBoxes, null);
        }

        public RangeDeposit(ResourceReference source, List<ResourceReference> destinations,
                List<ResourceReference> emptyBoxSources, AreaBounds packingArea, boolean refillExisting,
                RegionStorageMode defaultMode, boolean includeUnlocked) {
            this(source, destinations, emptyBoxSources, packingArea, refillExisting, defaultMode, includeUnlocked, false);
        }

        public RangeDeposit(List<ResourceReference> destinations) {
            this(null, destinations, List.of(), null, true, RegionStorageMode.NORMAL, true);
        }

        public RangeDeposit(ResourceReference destination) {
            this(List.of(destination));
        }
    }

    /** Snapshots use the original cargo keys. An intact incoming box counts once.
     * Newly packed contents count only after the destination confirms the recovered box. */
    public interface RangeTransfer extends TaskModuleExecutor {
        Quantities quantities();
        Optional<String> failureReason();

        /** Confirmed cargo by physical destination, using the same units as quantities(). */
        default Map<BlockPosition, Map<String, Integer>> confirmedByContainer() { return Map.of(); }

        /** Exact surface items by physical destination, counting a delivered box as one.
         * Empty-only transfers include prior deposits still attributed to the same batch. */
        default Map<BlockPosition, Map<String, Integer>> ownDeposits() { return Map.of(); }

        /** True only when this delivery confirmed every reachable destination full.
         * Unchecked bins, stack space in ordinary storage and refillable boxes prevent confirmation. */
        default boolean rangeFull() { return false; }

        default long confirmedTotal() {
            return quantities().confirmed().values().stream().mapToLong(Integer::longValue).sum();
        }
    }

    /** Creates a lazy delivery. Only starting the returned executor may move or open containers. */
    public RangeTransfer depositRange(RangeDeposit request) {
        if (rangeDelivery == null) throw new UnsupportedOperationException("当前环境未提供仓库范围交付");
        return rangeDelivery.apply(request);
    }

    /** Resolve an approved source without opening or moving to any container. */
    public List<ContainerTarget> sources(ResourceReference ref, Set<BlockPosition> excluded) {
        var forbidden = excluded.stream().map(p -> stock.position(new ContainerTarget(p, "container")))
                .collect(java.util.stream.Collectors.toSet());
        return ContainerTarget.distinct(resolveSources.apply(ref).stream()
                .filter(target -> !forbidden.contains(stock.position(target))
                        && target.entrances().stream().noneMatch(excluded::contains)).toList());
    }

    public Transfer withdraw(ResourceReference ref, Set<BlockPosition> excluded, List<Item> items) {
        var allowed = sources(ref, excluded);
        if (ref.type() != ResourceType.CATEGORY_ZONE || resolveCategories == null) return withdraw(allowed, items);
        var categories = resolveCategories.apply(ref);
        var routes = new LinkedHashMap<String, Set<BlockPosition>>();
        for (var item : items) {
            var positions = routes.computeIfAbsent(use.requestId(item.itemId()), ignored -> new HashSet<>());
            if (use != ItemUse.MATERIAL && ItemIdentity.isBox(item.itemId())) {
                categories.forEach((id, targets) -> {
                    if (ItemIdentity.isBox(id)) targets.forEach(t -> positions.add(stock.position(t)));
                });
            } else {
                categories.getOrDefault(item.itemId(), List.of()).forEach(t -> positions.add(stock.position(t)));
            }
            if (item.stackLimit() != 1 || ItemIdentity.isBox(item.itemId())) continue;
            var family = UnstackableCategoryRule.familyCategory(item.itemId());
            var key = categories.containsKey(family) ? family : UnstackableCategoryRule.CATEGORY;
            categories.getOrDefault(key, List.of()).forEach(t -> positions.add(stock.position(t)));
        }
        return new Transfer(Operation.WITHDRAW, allowed, items, Map.of(), routes);
    }

    /** A guarded deposit rechecks the open menu before moving anything. Occupied bins
     * still need a visit because a player may have made room in the meantime. */
    public List<ContainerTarget> inspectionsBeforeCheckedDeposit(List<ContainerTarget> targets) {
        var plan = WarehouseInspectionPlan.of(distinctTargets(targets), target -> stock.recentRead(target)
                .filter(snapshot -> snapshot.occupiedSlots() == 0 && snapshot.counts().isEmpty()));
        stock.reportCache(targets, plan.reused().keySet(), "需核实可用空间");
        return plan.pending();
    }

    public List<ContainerTarget> dueForRefresh(List<ContainerTarget> targets) {
        var plan = WarehouseInspectionPlan.of(targets, target -> stock.recorded(target)
                .filter(read -> !stock.advice(target).due()));
        stock.reportCache(targets, plan.reused().keySet(), "明细不完整");
        return plan.pending();
    }

    /** Explicit, physical inventory. Read every chest before exposing a combined total. */
    public Stocktake stocktake(List<ContainerTarget> targets) {
        return new Stocktake(targets, false);
    }

    /** Visit all distinct targets. Skipped reads produce a FAILED terminal with confirmedTotals available. */
    public Stocktake stocktakeBestEffort(List<ContainerTarget> targets) {
        return new Stocktake(targets, true);
    }

    public record StocktakeFailure(ContainerTarget target, String reason) {}

    public final class Stocktake implements TaskModuleExecutor {
        private final ArrayDeque<ContainerTarget> pending = new ArrayDeque<>();
        private final Map<String, Integer> counts = new LinkedHashMap<>();
        private final List<StocktakeFailure> failures = new ArrayList<>();
        private final boolean skipFailures;
        private int successfulCount;
        private StockRead read;
        private WarehouseVisit visit;
        private ContainerTarget current;
        private TaskModuleResult terminal;
        private boolean stopping;

        private Stocktake(List<ContainerTarget> targets, boolean skipFailures) {
            this.skipFailures = skipFailures;
            pending.addAll(WarehouseRoute.order(context, distinctTargets(targets), Function.identity()));
        }

        public Map<String, Integer> totals() {
            if (terminal == null || terminal.state() != TaskModuleState.SUCCEEDED) {
                throw new IllegalStateException("仓库现场盘点尚未完整确认");
            }
            return confirmedTotals();
        }

        public Map<String, Integer> confirmedTotals() { return Map.copyOf(counts); }
        public int successfulCount() { return successfulCount; }
        public List<StocktakeFailure> failures() { return List.copyOf(failures); }
        public boolean hasFailures() { return !failures.isEmpty(); }
        public boolean cancelled() { return stopping && terminal != null; }

        public TaskModuleResult start() { return tick(); }
        public TaskModuleResult tick() {
            if (terminal != null) return terminal;
            if (visit == null) {
                if (stopping) return terminal = TaskModuleResult.failed("已取消仓库盘点");
                if (pending.isEmpty()) {
                    return terminal = hasFailures()
                            ? TaskModuleResult.failed("已盘点 " + successfulCount + " 个容器，跳过 " + failures.size() + " 个")
                            : TaskModuleResult.succeeded("仓库现场盘点完成");
                }
                current = pending.removeFirst();
                read = null;
                visit = new WarehouseVisit(context.navigation(), current, this::openForRead);
            }
            var result = visit.tick();
            if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
            visit = null;
            if (result.state() != TaskModuleState.SUCCEEDED) {
                // Strict reads historically kept any final observation supplied with a failed OPEN.
                if (!skipFailures && read != null) {
                    if (result.unconfirmed().isEmpty()) {
                        read.snapshot().ifPresent(snapshot -> stock.observe(current, snapshot));
                    } else {
                        stock.forget(current);
                    }
                }
                return failedRead(result);
            }
            var observed = observedContents();
            if (observed.isEmpty()) return failedRead(TaskModuleResult.failed(
                    read == null ? "未收到容器库存明细" : "未收到来源箱的完整盘点结果"));
            count(observed.get(), 1);
            if (packed != null) {
                for (var box : packed.boxesAt(current)) {
                    count(box.contents(), box.count());
                }
            }
            successfulCount++;
            if (stopping && skipFailures) return terminal = TaskModuleResult.failed("已取消仓库盘点");
            return TaskModuleResult.running("已盘点一个容器");
        }

        private TaskModuleExecutor openForRead() {
            var request = new ContainerInteraction(Operation.OPEN, ResourceReference.output("storage"), "", 0);
            var interaction = open.open(current, request, use);
            read = interaction instanceof StockRead stockRead ? stockRead : null;
            return interaction;
        }

        private Optional<Map<String, Integer>> observedContents() {
            // Legacy strict OPEN implementations publish their counts directly to the warehouse.
            if (read == null) return skipFailures ? Optional.empty() : stock.contents(current);
            var snapshot = read.snapshot();
            snapshot.ifPresent(contents -> stock.inspected(current, contents));
            return snapshot.map(ContainerStockSnapshot::counts);
        }

        private TaskModuleResult failedRead(TaskModuleResult result) {
            if (stopping) return terminal = skipFailures ? TaskModuleResult.failed("已取消仓库盘点") : result;
            stock.recheck(current);
            failures.add(new StocktakeFailure(current, result.message()));
            if (!skipFailures) return terminal = result;
            return TaskModuleResult.running("已跳过容器 " + current.position() + "，" + result.message());
        }

        private void count(Map<String, Integer> items, int copies) {
            items.forEach((key, quantity) -> {
                String id = use.stockId(key);
                if (id != null) counts.merge(id, Math.multiplyExact(quantity, copies), Math::addExact);
            });
        }
        public void requestStop() {
            if (terminal != null) return;
            stopping = true;
            if (visit != null) visit.requestStop();
        }
        public boolean safeToStop() { return visit == null; }
        public void cancel() { requestStop(); }
    }

    private record SourceBox(ContainerTarget source, StoredBox box) {}

    private final ItemUse use;
    private final WarehouseStock stock;
    private final TaskExecutionContext context;
    private final Interaction open;
    private final BoxInteraction boxes;
    private final PackedStock packed;
    private final Function<ResourceReference, List<ContainerTarget>> resolveSources;
    private final Function<ResourceReference, Map<String, List<ContainerTarget>>> resolveCategories;
    private final Function<RangeDeposit, RangeTransfer> rangeDelivery;
    private final OrganizationInspector organizationInspector;

    private WarehouseModule(TaskExecutionContext context,
            Interaction open, BoxInteraction boxes,
            PackedStock packed, Function<ResourceReference, List<ContainerTarget>> resolveSources,
            Function<ResourceReference, Map<String, List<ContainerTarget>>> resolveCategories, ItemUse use,
            Function<RangeDeposit, RangeTransfer> rangeDelivery, OrganizationInspector organizationInspector) {
        this.use = Objects.requireNonNull(use);
        this.stock = context.workspace().warehouse();
        stock.useAreas(new WarehouseCacheAreas(context.warehouses(), context.regions(),
                context.categoryZones(), context.coordinates()));
        this.context = context;
        this.open = open;
        this.boxes = boxes;
        this.packed = packed;
        this.resolveSources = resolveSources;
        this.resolveCategories = resolveCategories;
        this.rangeDelivery = rangeDelivery;
        this.organizationInspector = organizationInspector == null
                ? target -> OrganizationStatus.UNKNOWN : organizationInspector;
    }

    public static WarehouseModule forContext(TaskExecutionContext context,
            Interaction open) {
        return forContext(context, open, (target, key, withdraw, placement) -> {
            throw new UnsupportedOperationException("当前环境未提供指定潜影盒存取");
        });
    }

    public static WarehouseModule forContext(TaskExecutionContext context,
            Interaction open, BoxInteraction boxes) {
        return forContext(context, open, boxes, (PackedStock) null);
    }

    public static WarehouseModule forContext(TaskExecutionContext context,
            Interaction open, BoxInteraction boxes, OrganizationInspector inspector) {
        return new WarehouseModule(context, open, boxes, null,
                ref -> { throw new UnsupportedOperationException("当前环境未提供仓库范围解析"); },
                null, ItemUse.STORAGE, null, inspector);
    }

    public static WarehouseModule forContext(TaskExecutionContext context,
            Interaction open,
            BoxInteraction boxes, PackedStock packed) {
        return forContext(context, open, boxes, packed, ref -> {
            throw new UnsupportedOperationException("当前环境未提供仓库范围解析");
        });
    }

    /** For providers that already supply an approved, fixed range of containers. */
    public static WarehouseModule forContext(TaskExecutionContext context, Interaction open,
            BoxInteraction boxes, PackedStock packed, Function<ResourceReference, List<ContainerTarget>> sources) {
        return new WarehouseModule(context, open, boxes, packed, sources, null, ItemUse.STORAGE, null, null);
    }

    public static WarehouseModule forContext(TaskExecutionContext context, Interaction open,
            BoxInteraction boxes, PackedStock packed, Function<ResourceReference, List<ContainerTarget>> sources,
            Function<ResourceReference, Map<String, List<ContainerTarget>>> categories) {
        return forContext(context, open, boxes, packed, sources, categories, null);
    }

    public static WarehouseModule forContext(TaskExecutionContext context, Interaction open,
            BoxInteraction boxes, PackedStock packed, Function<ResourceReference, List<ContainerTarget>> sources,
            Function<ResourceReference, Map<String, List<ContainerTarget>>> categories,
            Function<RangeDeposit, RangeTransfer> rangeDelivery) {
        return new WarehouseModule(context, open, boxes, packed, sources,
                Objects.requireNonNull(categories), ItemUse.STORAGE, rangeDelivery, null);
    }

    public static WarehouseModule forContext(TaskExecutionContext context, Interaction open,
            BoxInteraction boxes, PackedStock packed, Function<ResourceReference, List<ContainerTarget>> sources,
            Function<ResourceReference, Map<String, List<ContainerTarget>>> categories,
            Function<RangeDeposit, RangeTransfer> rangeDelivery, OrganizationInspector inspector) {
        return new WarehouseModule(context, open, boxes, packed, sources,
                Objects.requireNonNull(categories), ItemUse.STORAGE, rangeDelivery, inspector);
    }

    /** Independent request rules over the same physical inventory. */
    public WarehouseModule forUse(ItemUse use) {
        return new WarehouseModule(context, open, boxes, packed, resolveSources, resolveCategories, use,
                rangeDelivery, organizationInspector);
    }

    /** Read-only storage-policy inspection used by organization selection. */
    public OrganizationInspector organizationInspector() {
        return organizationInspector;
    }

    public WarehouseVisit withdrawBox(ContainerTarget source, String exactKey) {
        return visitBox(source, exactKey, true);
    }

    public WarehouseVisit returnBox(ContainerTarget source, String recoveredKey) {
        return visitBox(source, recoveredKey, false);
    }

    private WarehouseVisit visitBox(ContainerTarget target, String key, boolean withdraw) {
        if (key == null || !ItemIdentity.isBox(key)) {
            throw new IllegalArgumentException("请指定现场识别的潜影盒");
        }
        return new WarehouseVisit(context.navigation(), target, () -> withdraw ? boxes.borrow(context, target, key)
                : boxes.move(target, key, false, WithdrawalPlacement.CARGO));
    }

    public List<Candidate> query(List<ContainerTarget> allowed, String itemId) {
        var candidates = new ArrayList<Candidate>();
        for (var target : distinctTargets(allowed)) {
            var count = stock.contents(target).map(items -> {
                int quantity = use.total(items, itemId);
                if (packed != null) {
                    for (var box : packed.boxesAt(target)) {
                        quantity = Math.addExact(quantity, Math.multiplyExact(box.count(), use.total(box.contents(), itemId)));
                    }
                }
                return OptionalInt.of(quantity);
            })
                    .orElseGet(OptionalInt::empty);
            candidates.add(new Candidate(target, count, stock.capacity(target)));
        }
        return List.copyOf(candidates);
    }

    private List<ContainerTarget> distinctTargets(List<ContainerTarget> allowed) {
        var seen = new HashSet<BlockPosition>();
        return ContainerTarget.distinct(allowed).stream().filter(target -> seen.add(stock.position(target))).toList();
    }

    public Transfer depositAvailable(List<ContainerTarget> allowed, List<Item> items) {
        var ids = new HashSet<String>();
        items.forEach(item -> ids.add(item.itemId()));
        var route = WarehouseRoute.order(context, distinctTargets(allowed), Function.identity());
        var ordered = WarehouseRoute.bySpace(route, 1, target -> {
            if (stock.advice(target).due()) return -1;
            return stock.recorded(target).filter(read -> read.occupiedSlots() == read.slots()
                    && read.counts().keySet().stream().noneMatch(k -> ids.contains(ItemIdentity.base(k))))
                    .map(read -> 0).orElse(-1);
        }, Set.of());
        return deposit(ordered, items);
    }

    public Transfer deposit(List<ContainerTarget> allowed, List<Item> items) {
        return deposit(allowed, items, Map.of());
    }

    /** A listed bin accepts only its configured IDs. Unlisted bins accept the whole request. */
    public Transfer deposit(List<ContainerTarget> allowed, List<Item> items,
            Map<ContainerTarget, Set<String>> acceptedItems) {
        return new Transfer(Operation.DEPOSIT, allowed, items, acceptedItems, Map.of());
    }

    public Transfer withdraw(List<ContainerTarget> allowed, List<Item> items) {
        return new Transfer(Operation.WITHDRAW, allowed, items, Map.of(), Map.of());
    }

    /** Finish the preferred range, including packed stock, before visiting fallback bins. */
    public Transfer withdrawPreferred(List<ContainerTarget> allowed, Set<BlockPosition> preferred,
            List<Item> items) {
        var transfer = withdraw(allowed, items);
        transfer.preferred = Set.copyOf(preferred);
        return transfer;
    }

    /** Material quantities use requested IDs. Unconfirmed source boxes keep their exact keys. */
    public enum Limit { RANGE, CAPACITY }

    public final class Transfer implements TaskModuleExecutor {
        private final Map<String, Limit> limits = new LinkedHashMap<>();

        /** Only ordinary, confirmed shortfalls allow a caller to continue a batch. */
        public java.util.Optional<Limit> limit(String itemId) {
            if (terminal == null || stopping || cleanupFailed || !unconfirmed.isEmpty()) return java.util.Optional.empty();
            return java.util.Optional.ofNullable(limits.get(itemId));
        }

        private TaskModuleResult limited(Limit limit, String reason) {
            limits.put(items.get(itemIndex).itemId(), limit);
            return nextItem(reason);
        }

        private final Operation operation;
        private final List<ContainerTarget> allowed;
        private final List<Item> items;
        private final Map<BlockPosition, Set<String>> acceptedItems;
        private final Map<String, Set<BlockPosition>> withdrawalRoutes;
        private final Map<String, Integer> confirmed = new LinkedHashMap<>();
        private final Map<String, Integer> remaining = new LinkedHashMap<>();
        private final Map<String, Integer> unconfirmed = new LinkedHashMap<>();
        private final Set<String> reasons = new LinkedHashSet<>();
        private Set<BlockPosition> preferred = Set.of();
        private boolean fallback;
        private int itemIndex;
        private List<ContainerTarget> candidates;
        private int next;
        private boolean visitFailed;
        private final ArrayDeque<SourceBox> sourceBoxes = new ArrayDeque<>();
        private TaskModuleExecutor unpacking;
        private boolean cleanupFailed;
        private WarehouseVisit visit;
        private WarehouseAccess account;
        private ContainerTarget target;
        private int sent;
        private boolean stopping;
        private TaskModuleResult terminal;

        private Transfer(Operation operation, List<ContainerTarget> allowed, List<Item> items,
                Map<ContainerTarget, Set<String>> accepted, Map<String, Set<BlockPosition>> withdrawalRoutes) {
            this.operation = operation;
            this.withdrawalRoutes = withdrawalRoutes;
            this.allowed = List.copyOf(allowed);
            var grouped = new LinkedHashMap<String, Item>();
            var originalIds = new HashSet<String>();
            for (var item : items) {
                if (!originalIds.add(item.itemId())) throw new IllegalArgumentException("清单中物品 ID 重复");
                String id = use.requestId(item.itemId());
                grouped.merge(id, new Item(id, item.count(), item.stackLimit()), (a, b) ->
                        new Item(id, Math.addExact(a.count(), b.count()), Math.min(a.stackLimit(), b.stackLimit())));
            }
            this.items = List.copyOf(grouped.values());
            var byPosition = new LinkedHashMap<BlockPosition, Set<String>>();
            accepted.forEach((target, ids) -> {
                var acceptedIds = ids.stream().map(use::requestId).collect(java.util.stream.Collectors.toUnmodifiableSet());
                var previous = byPosition.put(stock.position(target), acceptedIds);
                if (previous != null && !previous.equals(acceptedIds)) {
                    throw new IllegalArgumentException("同一容器的收纳规则冲突");
                }
            });
            this.acceptedItems = Map.copyOf(byPosition);
            this.items.forEach(item -> remaining.put(item.itemId(), item.count()));
        }

        public Quantities quantities() {
            return new Quantities(confirmed, remaining, unconfirmed);
        }

        @Override
        public TaskModuleResult start() {
            return tick();
        }

        @Override
        public TaskModuleResult tick() {
            if (terminal != null) return terminal;
            if (unpacking != null) return settleBox(unpacking.tick());
            if (visit != null) return settle(visit.tick());
            if (operation == Operation.DEPOSIT) return nextDeposit();
            if (stopping || itemIndex == items.size()) return finish();
            var item = items.get(itemIndex);
            if (candidates == null) {
                var route = withdrawalRoutes.getOrDefault(item.itemId(), Set.of());
                var sources = withdrawalRoutes.isEmpty() ? allowed : allowed.stream()
                        .filter(t -> route.contains(stock.position(t))).toList();
                if (!withdrawalRoutes.isEmpty() && sources.isEmpty()) return nextItem("未找到对应分类箱");
                if (!preferred.isEmpty()) {
                    sources = sources.stream().filter(t ->
                            preferred.contains(stock.position(t)) != fallback).toList();
                }
                var available = query(sources, item.itemId());
                if (dev.stowling.v2.runtime.TaskTrace.active()) {
                    long unknown = available.stream().filter(c -> c.recordedCount().isEmpty()).count();
                    long stocked = available.stream().filter(c -> c.recordedCount().orElse(0) > 0).count();
                    dev.stowling.v2.runtime.TaskTrace.event("DECISION", "warehouse.order",
                            "物品=" + item.itemId() + "，优先有货=" + stocked + "，其次未知=" + unknown
                                    + "，最后无货=" + (available.size() - stocked - unknown));
                }
                candidates = WarehouseRoute.withdrawals(context, available);
                next = 0;
                visitFailed = false;
            }
            if (next == candidates.size() && sourceBoxes.isEmpty()) {
                if (!preferred.isEmpty() && !fallback) {
                    fallback = true;
                    candidates = null;
                    return TaskModuleResult.running("从其他来源补足缺口");
                }
                if (withdrawalRoutes.isEmpty()) return limited(Limit.RANGE, "候选容器已用尽");
                return nextItem(visitFailed ? "未能取齐，部分分类箱无法核实" : "对应分类箱库存不足");
            }
            context.inventory().observe();
            var contents = context.inventory().backpackContents();
            if (contents.isEmpty()) {
                reasons.add("背包不可用");
                return finish();
            }
            if (next == candidates.size()) {
                int wanted = Math.min(remaining.get(item.itemId()),
                        withdrawalCapacity(contents.get(), item, WithdrawalPlacement.CARGO));
                if (wanted == 0) return limited(Limit.CAPACITY, "背包没有可用容量");
                var loan = sourceBoxes.removeFirst();
                target = loan.source();
                var box = loan.box();
                dev.stowling.v2.runtime.TaskTrace.event("DECISION", "warehouse.unpack",
                        "散货不足，来源箱=" + target.position() + "，盒子=" + box.key() + "，需求=" + wanted);
                var demand = new ArrayList<Item>();
                demand.add(new Item(item.itemId(), wanted, item.stackLimit()));
                for (int i = itemIndex + 1; i < items.size(); i++) {
                    var other = items.get(i);
                    var id = other.itemId();
                    if (!remaining.containsKey(id) || use.total(box.contents(), id) == 0) continue;
                    if (!withdrawalRoutes.isEmpty()
                            && !withdrawalRoutes.getOrDefault(id, Set.of()).contains(stock.position(target))) continue;
                    demand.add(new Item(id, remaining.get(id), other.stackLimit()));
                }
                unpacking = packed.unpack(target, box.key(), List.copyOf(demand), use);
                return settleBox(unpacking.start());
            }
            target = candidates.get(next++);
            sent = Math.min(remaining.get(item.itemId()), withdrawalCapacity(contents.get(), item, use.withdrawalPlacement()));
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "warehouse.withdraw",
                    "目标=" + target.position() + "，候选序号=" + next + "/" + candidates.size()
                            + "，物品=" + item.itemId() + "，剩余需求=" + remaining.get(item.itemId()) + "，本次可取=" + sent);
            if (sent == 0) return limited(Limit.CAPACITY, "背包没有可用容量");
            var request = new ContainerInteraction(operation, ResourceReference.output("storage"),
                    item.itemId(), sent, use.withdrawalPlacement());
            visit = new WarehouseVisit(context.navigation(), target, () -> {
                account = new WarehouseAccess(context, target);
                return open.open(target, request, use);
            });
            return settle(visit.start());
        }

        private TaskModuleResult nextDeposit() {
            if (stopping || remaining.isEmpty()) return finish();
            if (candidates == null) candidates = distinctTargets(allowed);
            if (next == candidates.size()) {
                reasons.add("候选容器已用尽");
                return finish();
            }
            context.inventory().observe();
            var contents = context.inventory().backpackContents();
            if (contents.isEmpty()) {
                reasons.add("背包不可用");
                return finish();
            }
            target = candidates.get(next++);
            var accepted = acceptedItems.get(stock.position(target));
            var targetUse = accepted != null && use == ItemUse.STORAGE ? ItemUse.CLASSIFIED_STORAGE : use;
            if (depositPlan(contents.get().unlockedItems(), accepted, targetUse).isEmpty()) {
                boolean excluded = accepted != null && remaining.keySet().stream().noneMatch(accepted::contains);
                dev.stowling.v2.runtime.TaskTrace.event("DECISION", "warehouse.skip",
                        "跳过=" + target.position() + (excluded ? "，分类规则不接收" : "，没有匹配的未锁定物品")
                                + "，剩余=" + remaining);
                return TaskModuleResult.running("当前容器没有可存入的物品");
            }
            visit = new WarehouseVisit(context.navigation(), target, () -> {
                context.inventory().observe();
                var plan = depositPlan(context.inventory().unlockedItems(), accepted, targetUse);
                if (plan.isEmpty()) return WarehouseVisit.declined("背包没有可存入的物品");
                dev.stowling.v2.runtime.TaskTrace.event("DECISION", "warehouse.deposit",
                        "按指定顺序存入=" + target.position() + "，本次=" + plan);
                return depositBatch(plan);
            });
            return settle(visit.start());
        }

        private Map<String, Integer> depositPlan(Map<String, Integer> unlocked, Set<String> accepted, ItemUse targetUse) {
            var plan = new LinkedHashMap<String, Integer>();
            remaining.forEach((id, needed) -> {
                if (accepted != null && !accepted.contains(id)) return;
                int left = needed;
                for (var entry : targetUse.depositItems(unlocked, id).entrySet()) {
                    int count = Math.min(left, entry.getValue());
                    plan.put(entry.getKey(), count);
                    left -= count;
                    if (left == 0) break;
                }
            });
            return plan;
        }

        private TaskModuleExecutor depositBatch(Map<String, Integer> plan) {
            var access = new WarehouseAccess(context, target);
            return new TaskModuleExecutor() {
                public TaskModuleResult start() {
                    return receive(access.startDeposit("managed", plan, WarehouseAccess.DepositMode.ORDINARY));
                }
                public TaskModuleResult tick() { return receive(access.pollDeposit("managed")); }

                private TaskModuleResult receive(ContainerTransferResult result) {
                    if (result.state() == ContainerTransferState.PENDING) return TaskModuleResult.waiting(result.message());
                    recordQuantities(result.transferred(), confirmed);
                    recordQuantities(result.unconfirmed(), unconfirmed);
                    return result.state() == ContainerTransferState.SUCCEEDED && result.remaining().isEmpty()
                            ? TaskModuleResult.succeeded(result.message()) : TaskModuleResult.failed(result.message());
                }

                // Cancellation still needs the final receipt from pollDeposit().
                public void cancel() { context.containerTransfers().cancelDeposit(); }
                public boolean safeToStop() { return false; }
            };
        }

        private void recordQuantities(Map<String, Integer> exactCounts, Map<String, Integer> totals) {
            exactCounts.forEach((key, count) -> {
                String id = use.requestId(ItemIdentity.base(key));
                totals.merge(id, count, Math::addExact);
                int left = remaining.get(id) - count;
                if (left == 0) remaining.remove(id);
                else remaining.put(id, left);
            });
        }

        private int withdrawalCapacity(BackpackModule.Contents backpack, Item item, WithdrawalPlacement placement) {
            // Empty slots are shared by all component variants. Count their capacity only once.
            boolean cargo = placement == WithdrawalPlacement.CARGO;
            int empty = Math.multiplyExact(cargo ? backpack.cargoFreeSlots() : backpack.freeSlots(), item.stackLimit());
            int capacity = empty;
            for (var key : backpack.unlockedItems().keySet()) {
                if (use.matches(item.itemId(), key)) {
                    int forKey = cargo ? backpack.cargoRemainingCapacity(key, item.stackLimit())
                            : backpack.remainingCapacity(key, item.stackLimit());
                    capacity += forKey - empty;
                }
            }
            return capacity;
        }

        private TaskModuleResult settle(TaskModuleResult result) {
            if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) {
                return result;
            }
            boolean interactionStarted = visit.interactionStarted();
            dev.stowling.v2.runtime.TaskTrace.event("DECISION", "warehouse.visit",
                    "目标=" + target.position() + "，已开始交互=" + interactionStarted + "，结果=" + result.message());
            visit = null;
            if (!interactionStarted) {
                visitFailed = true;
                reasons.add(result.message());
                return stopping ? finish() : TaskModuleResult.running("尝试下一个仓库容器");
            }
            if (operation == Operation.DEPOSIT) {
                if (result.state() == TaskModuleState.FAILED) reasons.add(result.message());
                if (!unconfirmed.isEmpty()) reasons.add("本次容器操作数量未确认");
                if (stopping || !unconfirmed.isEmpty() || remaining.isEmpty()) return finish();
                return TaskModuleResult.running("已结算当前容器，继续处理余量");
            }
            String id = items.get(itemIndex).itemId();
            var receipt = result.containerReceipt();
            int moved = receipt == null ? 0 : receipt.confirmedCount();
            int unknown = receipt == null ? sent : receipt.unknownCount();
            if (moved > 0) {
                account.withdraw(receipt.transferred(), Map.of());
                confirmed.merge(id, moved, Math::addExact);
            }
            account = null;
            int left = remaining.get(id) - moved - unknown;
            if (left == 0) remaining.remove(id);
            else remaining.put(id, left);
            if (unknown > 0) {
                unconfirmed.put(id, unknown);
                stock.forget(target);
                reasons.add("本次容器操作数量未确认");
                return finish();
            }
            if (stopping) return finish();
            if (left == 0) return nextItem(null);
            if (packed != null) {
                for (var box : packed.boxesAt(target)) {
                    if (use.total(box.contents(), id) == 0) continue;
                    for (int i = 0; i < box.count(); i++) {
                        sourceBoxes.addLast(new SourceBox(target, box));
                    }
                }
            }
            if (result.state() == TaskModuleState.FAILED) reasons.add(result.message());
            return TaskModuleResult.running("已结算当前容器，继续处理余量");
        }

        private TaskModuleResult settleBox(TaskModuleResult result) {
            if (result.state() == TaskModuleState.RUNNING || result.state() == TaskModuleState.WAITING) return result;
            unpacking = null;
            var receipt = result.containerReceipt();
            String id = items.get(itemIndex).itemId();
            if (receipt != null) {
                context.inventory().recordWithdrawn(context.workspace().inventoryAccount(), receipt.transferred());
                recordQuantities(receipt.transferred(), confirmed);
                recordQuantities(receipt.unconfirmed(), unconfirmed);
            }
            // Material uncertainty is already counted under the requested ID. Keep other entries by exact key.
            result.unconfirmed().forEach((key, count) -> {
                if (receipt == null || !receipt.unconfirmed().containsKey(key)) unconfirmed.put(key, count);
            });
            if (result.state() != TaskModuleState.SUCCEEDED || !unconfirmed.isEmpty()) {
                cleanupFailed = true;
                reasons.add(result.message());
                return finish();
            }
            if (stopping) return finish();
            if (!remaining.containsKey(id)) return nextItem(null);
            if (receipt == null || receipt.confirmedCount() == 0) reasons.add(result.message());
            return TaskModuleResult.running("按剩余需求继续取料");
        }

        private TaskModuleResult nextItem(String reason) {
            if (reason != null) reasons.add(items.get(itemIndex).itemId() + " " + reason);
            fallback = false;
            do {
                itemIndex++;
            } while (itemIndex < items.size() && !remaining.containsKey(items.get(itemIndex).itemId()));
            sourceBoxes.clear();
            candidates = null;
            return itemIndex == items.size() ? finish() : TaskModuleResult.running("处理下一种物品");
        }

        private TaskModuleResult finish() {
            if (stopping) reasons.add("已取消仓库存取");
            boolean complete = !stopping && !cleanupFailed && remaining.isEmpty() && unconfirmed.isEmpty();
            String message = (operation == Operation.DEPOSIT ? "已存入 " : "已取出 ") + confirmed
                    + "，确定剩余 " + remaining + "，未确认 " + unconfirmed;
            if (!complete && !reasons.isEmpty()) message += "。" + String.join("；", reasons);
            dev.stowling.v2.runtime.TaskTrace.event(complete ? "RESULT" : "CAUSE", "warehouse.settle", message, 0, false);
            terminal = new TaskModuleResult(complete ? TaskModuleState.SUCCEEDED : TaskModuleState.FAILED,
                    message, unconfirmed);
            return terminal;
        }

        @Override
        public void requestStop() {
            if (terminal != null) return;
            stopping = true;
            if (unpacking != null) unpacking.requestStop();
            else if (visit == null) finish();
            else visit.requestStop();
        }

        @Override
        public boolean safeToStop() {
            return visit == null && unpacking == null;
        }

        @Override
        public void cancel() {
            if (terminal != null) return;
            stopping = true;
            if (unpacking != null) {
                unpacking.requestStop();
            } else if (visit != null) {
                visit.cancel();
                if (visit.safeToStop()) settle(visit.tick());
            } else {
                finish();
            }
        }
    }
}
