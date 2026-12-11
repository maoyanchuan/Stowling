package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.CraftingRecipeSnapshot;
import dev.stowling.automation.ItemIdentity;
import dev.stowling.automation.WorkstationInteractionResult.Residue;
import dev.stowling.automation.WorkstationType;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.*;
import static dev.stowling.client.automation.RestockCargo.add;

/** Runs one confirmed operation at a time. A tick never restarts an in-flight request. */
final class CraftRestockRound implements TaskModuleExecutor.FoodPausable {
    private enum FoodPause { NONE, REQUESTED, PAUSED }
    private static final String MATERIAL_FILTER = "按一盒用料筛选目标";
    private record Step(String label, Supplier<TaskModuleExecutor> start) {}
    private final UUID runId;
    private final RestockWork game;
    private final Consumer<CraftRestockResult> save;
    private final Deque<Step> steps = new ArrayDeque<>();
    private final Deque<RestockWork.Target> targets = new ArrayDeque<>();
    private final List<CraftRestockResult.SkippedTarget> skipped = new ArrayList<>();
    private final Map<String,Integer> restocked = new LinkedHashMap<>();
    private final RestockCargo.Routed surplus = new RestockCargo.Routed(), byproducts = new RestockCargo.Routed();
    private RestockWork.Target target;
    private RestockTargets.Gap gap;
    private CraftingRecipeSnapshot book;
    private Set<WorkstationType> stations;
    private RestockSources.Ledger stock;
    private RestockCargo cargo = new RestockCargo();
    private TaskModuleExecutor active;
    private String label, stopReason = "";
    private TaskModuleResult terminal;
    private FoodPause foodPause = FoodPause.NONE;
    private boolean stopping, settling, unsafe, multiLevel;
    private int allowance, reused, delivered, plannedBoxes;
    private List<ContainerTarget> supplies = List.of();
    private Map<BlockPosition,RestockStock> targetReads = Map.of();
    private final Map<ContainerTarget,RestockCargo.LooseRoom> spareRooms = new LinkedHashMap<>();

    CraftRestockRound(UUID runId, CraftRestockConfig config, RestockWork game, Consumer<CraftRestockResult> save) {
        this.runId = runId;
        this.game = game;
        this.save = save;
        allowance = config.maxBoxes();
        next("筛选目标分类箱", () -> {
            targets.addAll(game.targets());
            if (targets.isEmpty()) finish("缓存筛选后没有需要现场查看的目标箱", Map.of());
            else prepare();
        });
    }

    private void action(String message, Supplier<TaskModuleExecutor> start) { steps.add(new Step(message,start)); }
    private void next(String message, Runnable f) { action(message, () -> { f.run(); return null; }); }

    /** Insert the decisions from this receipt before the outstanding schedule. */
    private void expand(Runnable f) {
        var later = new ArrayDeque<>(steps);
        steps.clear();
        f.run();
        steps.addAll(later);
    }

    public TaskModuleResult start() { return tick(); }
    public TaskModuleResult tick() {
        if (terminal != null) return terminal;
        if (pausedForFood()) return TaskModuleResult.waiting("补货已到进食安全节点");
        try {
            TaskModuleResult r;
            if (book != null && !unsafe) {
                try {
                    if (game.crafting().snapshot() != book) {
                        unsafe = true;
                        stopReason = "配方快照已失效";
                    }
                } catch (RuntimeException unavailable) {
                    unsafe = true;
                    stopReason = "无法核对当前配方快照：" + unavailable.getMessage();
                }
                if (unsafe) {
                    if (active == null) return finish(stopReason, Map.of());
                    active.requestStop();
                }
            }
            if (active != null) r = active.tick();
            else {
                if (stopping && !settling) beginSettlement();
                else if (foodPause == FoodPause.REQUESTED && !settling && book != null) {
                    if (target == null || plannedBoxes == 0) {
                        if (target != null) targets.addFirst(target);
                        return suspendOrFinish();
                    }
                    beginSettlement();
                }
                if (terminal != null) return terminal;
                var step = steps.removeFirst();
                label = step.label();
                active = step.start().get();
                if (active == null) {
                    if (pausedForFood()) return TaskModuleResult.waiting("补货已到进食安全节点");
                    return terminal != null ? terminal : TaskModuleResult.running(label);
                }
                r = active.start();
            }
            if (ClassificationTransfers.pending(r)) return new TaskModuleResult(r.state(), label + " · " + r.message());
            active = null;
            if (!r.unconfirmed().isEmpty() || unsafe)
                return finish(stopReason.isEmpty() ? "待现场核对：" + r.message() : stopReason, r.unconfirmed());
            if (r.state() != TaskModuleState.SUCCEEDED) return failure(r.message());
            return terminal != null ? terminal : TaskModuleResult.running(label);
        } catch (RuntimeException ex) {
            if (active != null) unsafe = true;
            active = null;
            return failure(Objects.toString(ex.getMessage(),ex.getClass().getSimpleName()));
        }
    }

    private TaskModuleResult failure(String why) {
        if (terminal != null) return terminal;
        if (unsafe || settling) return finish("收尾需现场核对：" + why, Map.of());
        stopReason = why;
        stopping = true;
        beginSettlement();
        return terminal != null ? terminal : TaskModuleResult.running("正在收尾：" + why);
    }

    public void requestStop() {
        foodPause = FoodPause.NONE;
        if (stopping || settling) { stopping = true; return; }
        stopping = true;
        if (active != null && (label.equals("小批制作") || label.startsWith("盘点"))) active.requestStop();
    }
    public boolean safeToStop() { return terminal != null; }
    public void cancel() { requestStop(); }

    public void requestFoodPause() {
        if (foodPause != FoodPause.NONE || terminal != null || stopping) return;
        foodPause = FoodPause.REQUESTED;
        if (!settling && active != null && (label.startsWith("盘点") || label.equals("小批制作")))
            active.requestStop();
    }

    public boolean pausedForFood() { return foodPause == FoodPause.PAUSED; }

    private TaskModuleResult suspendOrFinish() {
        steps.clear();
        target = null;
        book = null;
        settling = false;
        if (allowance <= 0 || targets.isEmpty()) {
            nextTarget();
            return terminal;
        }
        foodPause = FoodPause.PAUSED;
        return TaskModuleResult.waiting("补货已到进食安全节点");
    }

    public void resumeAfterFood() {
        if (!pausedForFood()) return;
        foodPause = FoodPause.NONE;
        next("重新检查工位与配方", this::prepare);
    }

    private void prepare() {
        stations = game.stations();
        if (stations.isEmpty()) {
            String reason = "没有可用工作台或切石机";
            targets.forEach(t -> note(t, reason));
            finish(reason, Map.of());
            return;
        }
        book = game.crafting().snapshot();
        targets.removeIf(t -> {
            if (book.find(t.item()).candidates().stream().anyMatch(r -> stations.contains(r.layout().workstation())))
                return false;
            note(t, "没有可用工位配方");
            return true;
        });
        if (targets.isEmpty()) { finish("没有可用工位配方", Map.of()); return; }
        supplies = game.supplies();
        inspectSources();
    }

    private void inspectSources() {
        var sources = game.sources();
        action("盘点原材料来源", () -> game.inspect(sources, reads -> {
            if (foodPause == FoodPause.REQUESTED || stopping) return;
            stock = RestockSources.inventory(sources, t -> Optional.ofNullable(reads.get(t.physicalPosition())));
            next(MATERIAL_FILTER, this::filterByMaterials);
        }));
    }

    private void filterByMaterials() {
        if (stock.available().isEmpty()) {
            String reason = stock.unknown().isEmpty() ? "全部原料来源已确认无可用材料"
                    : "已知原料来源无可用材料，部分来源无法打开核实";
            targets.forEach(t -> note(t, reason));
            finish(reason, Map.of());
            return;
        }
        new MaterialFilter().advance();
    }

    // Only the queued continuation owns this scan. Pausing or stopping clears the queue.
    private final class MaterialFilter {
        private static final int QUERIES_PER_TICK = 4;
        private static final int STEPS_PER_QUERY = 32;
        private final CraftingPlanningContext context = game.crafting().prepare(book, stock.available(), stations);
        private final List<RestockWork.Target> candidates = targets.stream()
                .filter(t -> context.reachableItems().contains(t.item())).toList();
        private final Set<RestockWork.Target> enough = new HashSet<>();
        private int cursor;
        private CraftingPlanner.Query query;

        void advance() {
            for (int i = 0; i < QUERIES_PER_TICK && cursor < candidates.size(); i++) {
                var candidate = candidates.get(cursor);
                if (query == null) query = context.query(candidate.item(), 27 * candidate.limit());
                var status = query.advance(STEPS_PER_QUERY);
                if (status == CraftingPlanner.Status.COMPUTING) break;
                if (status == CraftingPlanner.Status.ENOUGH) enough.add(candidate);
                query = null;
                cursor++;
            }
            if (cursor < candidates.size()) {
                next(MATERIAL_FILTER, this::advance);
                return;
            }
            // Commit skips in configuration order only after the whole scan completes.
            targets.removeIf(t -> {
                if (enough.contains(t)) return false;
                note(t, "原料不足 1 盒" + (stock.unknown().isEmpty() ? "" : "（部分来源库存未知）"));
                return true;
            });
            if (targets.isEmpty()) finish("剩余目标的已知原料均不足 1 盒", Map.of());
            else nextTarget();
        }
    }

    private void nextTarget() {
        if (allowance <= 0 || targets.isEmpty() || stopping) {
            finish(allowance <= 0 ? "本轮盒数额度已用完" : stopping ? "已停止补货" : "已检查全部补货目标", Map.of());
            return;
        }
        target = targets.removeFirst();
        cargo = new RestockCargo();
        delivered = 0;
        plannedBoxes = 0;
        gap = null;
        spareRooms.clear();
        var chests = ContainerTarget.distinct(target.candidates().stream().map(RestockTargets.Candidate::target).toList());
        action("盘点目标箱 " + target.item(), () -> game.inspect(chests, reads -> {
            if (foodPause == FoodPause.REQUESTED || stopping) return;
            targetReads = reads;
            gap = RestockTargets.assess(target.item(),target.limit(),target.candidates(),allowance,reads);
            if (!gap.unknown().isEmpty()) {
                note("库存未知 " + gap.unknown().stream().map(ContainerTarget::position).toList());
                if (gap.rooms().isEmpty()) { advanceTarget(); return; }
            }
            if (gap.boxes() == 0) { skip(gap.reason()); return; }
            next("按已盘原料规划补货", this::plan);
        }));
    }

    private void note(RestockWork.Target t, String reason) {
        skipped.add(new CraftRestockResult.SkippedTarget(t.zone(), t.item(), reason));
    }
    private void note(String reason) { note(target, reason); }
    private void advanceTarget() {
        target = null;
        next("检查下一补货目标",this::nextTarget);
    }
    private void skip(String reason) { note(reason); advanceTarget(); }

    private void plan() {
        RestockPacking.Plan plan;
        try { plan = game.plan(gap,stock,book); }
        catch (IllegalStateException e) { skip(e.getMessage()); return; }
        if (plan.productBoxes() == 0) { skip(plan.reason() + (stock.unknown().isEmpty() ? "" : "（部分来源库存未知）")); return; }
        if (plan.extraBoxes() == 0) { schedule(plan); return; }
        action("盘点周转空盒", () -> game.inspect(supplies, boxes -> {
            if (foodPause == FoodPause.REQUESTED || stopping) return;
            long count = boxes.values().stream().flatMap(s -> s.stacks().stream())
                    .filter(s -> ItemIdentity.isEmptyBox(s.key())).mapToLong(RestockStock.Stack::count).sum();
            if (count >= plan.extraBoxes()) { schedule(plan); return; }
            if (plan.productBoxes() > 1) {
                // One delivery can free a packing box for the next visit to this target.
                var oneBox = new RestockTargets.Gap(gap.item(),gap.stackLimit(),gap.capacity(),1,"",gap.rooms(),gap.unknown());
                var smaller = game.plan(oneBox,stock,book);
                if (smaller.productBoxes() == 1 && smaller.extraBoxes() <= count) { schedule(smaller); return; }
            }
            skip("缺周转空盒，需要 " + plan.extraBoxes() + " 只，确认可领 " + count + " 只");
        }));
    }

    private void schedule(RestockPacking.Plan plan) {
        plannedBoxes = plan.productBoxes();
        var reserved = new HashMap<ContainerTarget,Integer>();
        var primary = RestockTargets.deliver(gap, (long)plannedBoxes*size(), Map.of(), Map.of());
        primary.allocations().forEach(a -> reserved.put(a.target(),a.loose()));
        for (var room : gap.rooms()) if (room.loose()>0) {
            spareRooms.put(room.target(),new RestockCargo.LooseRoom(targetReads.get(room.target().physicalPosition()),
                    target.item(),target.limit(),room.loose(),reserved.getOrDefault(room.target(),0)));
        }
        // Stage the box cargo from each trip at the workstation. Loose cargo stays in its source
        // until its cycle needs it, so multiple trips never accumulate loose stacks in the backpack.
        for (var trip : plan.trips()) {
            for (var loan : trip.loans()) {
                var b = new RestockCargo.Box(loan.box().source(),loan.box().key(),loan.box().contents(),true);
                cargo.loans.put(loan,b);
                borrow(b);
            }
            if (trip.extraBoxes() > 0) action("领取周转空盒 " + trip.extraBoxes(), () ->
                    game.supply(supplies,trip.extraBoxes(),keys -> expand(() -> keys.forEach((key,n) -> {
                        for (int i=0; i<n; i++) {
                            var b = new RestockCargo.Box(null,key,Map.of(),false);
                            b.held = true;
                            cargo.boxes.add(b);
                            place(b);
                        }
                    }))));
            for (var loan : trip.loans()) place(cargo.loans.get(loan));
        }
        for (var c : plan.cycles()) {
            for (var l : c.loose()) {
                var origin = new RestockCargo.Origin(l.source(),l.key());
                withdraw(l.source(),l.key(),l.count(),n -> add(cargo.raw,origin,n));
            }
            for (var d : c.draws()) draw(d);
            action("小批制作", () -> game.craft(book,c.batch().craft(),receipt -> {
                if (receipt.unconfirmedCrafts() != 0 || !receipt.residues().isEmpty()) {
                    unsafe = true;
                    var details = new StringJoiner("；");
                    if (receipt.reason() != null && !receipt.reason().isBlank()) details.add(receipt.reason());
                    details.add("制作次数未确认 " + receipt.unconfirmedCrafts());
                    for (var residue : receipt.residues()) {
                        String location = residue.cell() == Residue.CURSOR ? "光标残留" : "工位残留（格 " + (residue.cell() + 1) + "）";
                        details.add(location + " " + residue.itemKey() + " × " + residue.count());
                    }
                    stopReason = details.toString();
                }
                try {
                    cargo.settleCraft(c.batch(),receipt);
                } catch (ArithmeticException | IllegalStateException mismatch) {
                    unsafe = true;
                    throw mismatch;
                }
                var craftSteps = c.batch().craft().steps();
                if (craftSteps.size() > 1 && receipt.confirmedCrafts() > craftSteps.getFirst().crafts())
                    multiLevel = true;
                if (!unsafe && receipt.state() == CraftingExecutionResult.State.SUCCEEDED
                        && !matchesPlan(c.batch().craft(),receipt)) {
                    unsafe = true;
                    stopReason = "实耗、实产或返还与小批配方不符";
                }
            }));
            next("分流本批余料", () -> expand(() -> c.batch().release().forEach((key,n) -> {
                if (!key.equals(target.item())) release(key,n);
            })));
            next("装入已腾空的盒子", () -> expand(() -> pack(c.packingPrefix())));
            for (var d : c.advance()) draw(d);
            next("装入本批成品", () -> expand(() -> pack(c.batch().pack()-c.packingPrefix())));
        }
        next("回收工作区临时盒",this::beginSettlement);
    }

    private static boolean matchesPlan(CraftingPlan plan, CraftingExecutionResult r) {
        var inputs = new LinkedHashMap<String,Long>();
        var outputs = new LinkedHashMap<String,Long>();
        for (var step : plan.steps()) {
            step.inputs().values().forEach(k -> inputs.merge(k,(long)step.crafts(),Long::sum));
            outputs.merge(step.resultPerCraft().itemKey(),step.produced(),Long::sum);
        }
        return inputs.equals(r.consumed()) && outputs.equals(r.products()) && plan.returned().equals(r.byproducts());
    }

    private void borrow(RestockCargo.Box b) {
        action("借出指定潜影盒", () -> after(game.borrow(b.origin,b.key), () -> {
            b.held = true;
            cargo.boxes.add(b);
        }));
    }

    private void place(RestockCargo.Box b) {
        action("放置工作区临时盒", () -> game.place(b.key,placed -> { b.placed=placed; b.held=false; }));
    }

    private void recover(RestockCargo.Box b) {
        action("回收工作区临时盒", () -> b.placed == null ? null : after(game.recover(b.placed,r -> {
            b.key=r.actualBoxItemKey();
            b.placed=null;
            b.held=true;
            if (!b.contents.equals(r.contents())) {
                unsafe=true;
                throw new IllegalStateException("回收盒内容与已确认的进出数量不符");
            }
        }), () -> {
            if (b.placed != null) throw new IllegalStateException("缺少临时盒的回收回执");
        }));
    }

    private TaskModuleExecutor after(TaskModuleExecutor job, Runnable done) {
        return MinecraftRestockWork.settled(job,r -> {
            if (r.state() == TaskModuleState.SUCCEEDED && r.unconfirmed().isEmpty()) done.run();
            return r;
        });
    }

    private void withdraw(ContainerTarget from, String key, int n, IntConsumer done) {
        action("取出原料 " + key, () -> exact(n, callback -> game.take(from,key,n,callback),done));
    }

    private TaskModuleExecutor exact(int wanted, Function<IntConsumer,TaskModuleExecutor> start, IntConsumer moved) {
        int[] actual = {0};
        return MinecraftRestockWork.settled(start.apply(n -> { actual[0]=n; moved.accept(n); }), r -> {
            if (r.state() == TaskModuleState.SUCCEEDED && r.unconfirmed().isEmpty() && wanted != actual[0])
                return TaskModuleResult.failed("请求 " + wanted + "，实际确认 " + actual[0]);
            return r;
        });
    }

    private void draw(RestockPacking.Draw d) {
        var b = cargo.loans.get(d.loan());
        action("从原料盒取出 " + d.key(), () -> exact(d.count(), cb ->
                game.take(b.placed.target(),d.key(),d.count(),cb), n -> {
            add(b.contents,d.key(),-n);
            add(cargo.raw,new RestockCargo.Origin(b.origin,d.key()),n);
        }));
    }

    private int size() { return 27 * target.limit(); }
    private void pack(int left) {
        for (var b : cargo.boxes) {
            if (left == 0) break;
            if (b.placed == null || b.packed == 0 && !b.contents.isEmpty()) continue;
            int n = Math.min(left,size()-b.packed);
            if (n == 0) continue;
            left -= n;
            action("装盒 " + target.item(), () -> exact(n, cb ->
                    game.deposit(List.of(b.placed.target()),target.item(),n,cb), moved -> {
                if (moved > 0 && b.loan && !b.reused) { b.reused=true; reused++; }
                b.packed+=moved;
                add(b.contents,target.item(),moved);
                add(cargo.products,target.item(),-moved);
            }));
        }
        if (left != 0) throw new IllegalStateException("没有足够的已确认空盒空间");
    }

    private void beginSettlement() {
        steps.clear();
        settling = true;
        if (target == null) { finish(stopReason.isEmpty() ? "已停止补货" : stopReason,Map.of()); return; }
        if (foodPause == FoodPause.REQUESTED || stopping && stopReason.isEmpty()) {
            // A craft receipt can arrive before its scheduled packing step.
            int space = cargo.boxes.stream().filter(b -> b.placed != null && (b.contents.isEmpty() || b.packed > 0))
                    .mapToInt(b -> size() - b.packed).sum();
            pack(Math.min(space, cargo.products.getOrDefault(target.item(), 0)));
        }
        for (var b : cargo.boxes) if (b.placed != null) recover(b);
        next("按目标箱规则交付",this::deliver);
    }

    private void deliver() {
        String item = target.item();
        int total = cargo.products.getOrDefault(item,0) + cargo.boxes.stream().mapToInt(b -> b.packed).sum();
        if (gap != null && total > 0) {
            var delivery = RestockTargets.deliver(gap,Math.min(total,(long)plannedBoxes*size()),Map.of(),Map.of());
            var full = new ArrayDeque<>(cargo.boxes.stream().filter(b -> b.packed == size()).toList());
            // Reserve the actual full boxes before opening any for loose delivery.
            for (var allocation : delivery.allocations()) {
                for (int i=0; i<allocation.fullBoxes() && !full.isEmpty(); i++) {
                    var b = full.removeFirst();
                    action("交付整盒成品", () -> game.deposit(List.of(allocation.target()),b.key,1,n -> {
                        if (n == 1) { b.held=false; delivered+=b.packed; b.packed=0; }
                    }));
                }
            }
            for (var allocation : delivery.allocations()) {
                if (allocation.loose()>0) sendLoose(allocation.target(),allocation.loose(),false);
                for (var fill : allocation.topUps()) {
                    next("补满目标半盒", () -> expand(() -> topUp(allocation.target(),fill)));
                }
            }
        }
        next("分流余物并归还借货",this::returns);
    }

    private void topUp(ContainerTarget destination, RestockTargets.TopUp fill) {
        // This chosen box contains only the target item (established by the fresh assessment).
        int originalCapacity = gap.rooms().stream().filter(room -> room.target().equals(destination))
                .flatMap(room -> room.topUps().stream()).filter(box -> box.boxKey().equals(fill.boxKey()))
                .findFirst().orElseThrow().capacity();
        var b = new RestockCargo.Box(destination,fill.boxKey(),Map.of(target.item(),size()-originalCapacity),false);
        borrow(b);
        place(b);
        next("填补目标半盒", () -> expand(() -> sendLoose(b.placed.target(),fill.capacity(),true,b)));
        recover(b);
        action("归还已补货半盒", () -> after(game.giveBack(destination,b.key), () -> {
            b.held=false; delivered+=b.packed; b.packed=0;
        }));
    }

    private void sendLoose(ContainerTarget destination, int amount, boolean filling, RestockCargo.Box... box) {
        next("交付散装成品", () -> expand(() -> {
            int n = Math.min(amount,target.limit());
            ensureLoose(n);
            action("存入目标箱", () -> game.deposit(List.of(destination),target.item(),n,moved -> {
                add(cargo.products,target.item(),-moved);
                if (filling) { add(box[0].contents,target.item(),moved); box[0].packed+=moved; }
                else delivered+=moved;
                if (amount>n && moved==n) expand(() -> sendLoose(destination,amount-n,filling,box));
            }));
        }));
    }

    private void ensureLoose(int n) {
        int need = n - cargo.products.getOrDefault(target.item(),0);
        for (var b : cargo.boxes) {
            if (need <= 0) break;
            if (!b.held || b.packed == 0) continue;
            int draw = Math.min(need,b.packed);
            need-=draw;
            place(b);
            action("拆出成品", () -> exact(draw,cb -> game.take(b.placed.target(),target.item(),draw,cb),moved -> {
                b.packed-=moved; add(b.contents,target.item(),-moved); add(cargo.products,target.item(),moved);
            }));
            recover(b);
        }
        if (need>0) throw new IllegalStateException("可交付成品与确认数量不符");
    }

    private void returns() {
        for (var b : cargo.boxes) if (b.held && b.packed>0) {
            next("拆出未入箱成品", () -> expand(() -> unpackRemainder(b)));
        }
        next("分流超产和副产物", () -> expand(() -> {
            for (var e : Map.copyOf(cargo.products).entrySet()) route(e.getKey(),e.getValue(),cargo.products,surplus);
            for (var e : Map.copyOf(cargo.returns).entrySet()) route(e.getKey(),e.getValue(),cargo.returns,byproducts);
        }));
        for (var e : Map.copyOf(cargo.raw).entrySet()) {
            var origin = e.getKey();
            action("归还剩余散料", () -> exact(e.getValue(),cb ->
                    game.deposit(List.of(origin.source()),origin.key(),e.getValue(),cb),n -> add(cargo.raw,origin,-n)));
        }
        for (var b : cargo.boxes) action("归还来源盒或多余空盒", () -> {
            if (!b.held) return null;
            if (!b.contents.isEmpty()) return after(game.giveBack(b.origin,b.key), () -> b.held=false);
            if (supplies.isEmpty()) throw new IllegalStateException("没有可归还的空盒仓库，空盒仍在背包");
            return exact(1,cb -> game.deposit(supplies,b.key,1,cb),n -> { if (n==1) b.held=false; });
        });
        next("结算本目标", () -> {
            if (cargo.boxes.stream().anyMatch(b -> b.placed != null || b.held)) {
                finish("收尾需现场核对：仍有未回收或未归还的盒子", Map.of());
                return;
            }
            boolean remainingGap = gap != null && gap.capacity() - delivered >= size();
            if (plannedBoxes > 0 && delivered < plannedBoxes * size())
                note("计划 " + plannedBoxes + " 盒，实际交付 " + delivered + " 件");
            var boxes = credit();
            if (stopping) { finish(stopReason.isEmpty() ? "已取消并完成收尾" : stopReason,Map.of()); return; }
            settling=false;
            if (foodPause == FoodPause.REQUESTED) {
                if (remainingGap && allowance > 0) targets.addFirst(target);
                suspendOrFinish();
                return;
            }
            if (boxes>0 && boxes==plannedBoxes && allowance>0 && gap.boxes()>plannedBoxes) targets.addFirst(target);
            target = null;
            if (allowance > 0 && !targets.isEmpty()) inspectSources();
            else nextTarget();
        });
    }

    private void unpackRemainder(RestockCargo.Box b) {
        place(b);
        int count = b.packed;
        while (count>0) {
            int n = Math.min(count,target.limit());
            count-=n;
            action("取出余量成品", () -> exact(n,cb -> game.take(b.placed.target(),target.item(),n,cb),moved -> {
                b.packed-=moved; add(b.contents,target.item(),-moved); add(cargo.products,target.item(),moved);
            }));
            route(target.item(),n,cargo.products,surplus);
        }
        recover(b);
    }

    private void release(String key,int n) {
        int returned = Math.min(n,cargo.returns.getOrDefault(key,0));
        if (returned>0) route(key,returned,cargo.returns,byproducts);
        if (n>returned) route(key,n-returned,cargo.products,surplus);
    }

    private void route(String key,int n,Map<String,Integer> held,RestockCargo.Routed routed) {
        int[] left={n};
        for (var e : spareRooms.entrySet()) action("分流到目标箱 " + key, () -> {
            int limit = game.stackLimit(key);
            int amount = Math.min(left[0],e.getValue().capacity(key,limit));
            if (amount==0) return null;
            return game.deposit(List.of(e.getKey()),key,amount,moved -> {
                e.getValue().received(key,moved,limit);
                left[0]-=moved;
                add(held,key,-moved);
                add(routed.stages.get(0),key,moved);
            });
        });
        for (int i=1;i<3;i++) {
            int stage=i;
            action("分流 " + key, () -> {
                if (left[0]==0) return null;
                var destinations = stage==1 ? game.robots() : game.overflow();
                return game.deposit(destinations,key,left[0],moved -> {
                    left[0]-=moved; add(held,key,-moved); add(routed.stages.get(stage),key,moved);
                });
            });
        }
        next("记录留包数量", () -> {
            add(held,key,-left[0]); add(routed.stages.get(3),key,left[0]);
        });
    }

    private int credit() {
        if (target==null || plannedBoxes==0) return 0;
        int main = Math.min(delivered,plannedBoxes*size());
        int boxes = main/size();
        add(restocked,target.item(),boxes);
        // Future plans are whole boxes. Even a partial delivery uses part of the last available box.
        allowance -= Math.ceilDiv(main, size());
        add(surplus.stages.get(0),target.item(),delivered-main);
        delivered=0;
        return boxes;
    }

    private TaskModuleResult finish(String reason, Map<String,Integer> unknown) {
        if (terminal != null) return terminal;
        steps.clear();
        credit();
        var ground = cargo.boxes.stream().filter(b -> b.placed!=null).map(b -> b.placed.target().position()).toList();
        int fullBoxes = restocked.values().stream().mapToInt(Integer::intValue).sum();
        // A failed recovery can add a second reason while settling a failed craft.
        String summary = (stopReason.isEmpty() || stopReason.equals(reason) ? "" : stopReason + "；")
                + reason + "；已补 " + fullBoxes + " 整盒，复用 " + reused + " 只原料盒"
                + (ground.isEmpty() ? "" : "；待回收盒 " + ground);
        boolean failed = unsafe || !unknown.isEmpty() || !ground.isEmpty() || !stopReason.isEmpty() || reason.contains("核对");
        var result = new CraftRestockResult(runId,System.currentTimeMillis(),summary,restocked,multiLevel,allowance==0,
                reused,surplus.result(),byproducts.result(),skipped);
        terminal = new TaskModuleResult(failed ? TaskModuleState.FAILED : TaskModuleState.SUCCEEDED,summary,unknown);
        try { save.accept(result); }
        catch (RuntimeException e) { terminal = TaskModuleResult.failed(summary + "；结果保存失败：" + e.getMessage()); }
        return terminal;
    }
}

