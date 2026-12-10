package dev.stowling.client.automation;

import dev.stowling.automation.*;
import dev.stowling.automation.CraftingRecipeSnapshot.*;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.*;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CraftRestockRoundTest {
    private static final String PRODUCT = "product", RAW = "raw", EMPTY = "minecraft:shulker_box";
    private static final ContainerTarget SOURCE = chest(1), SUPPLY = chest(2), ROBOT = chest(3),
            OVERFLOW = chest(4), TARGET = chest(5);
    private static final ContainerTarget BOX_TARGET = TARGET.withStandingArea(null,
            new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null));
    private static final int BOX_SIZE = 27 * 16;
    private final World world = new World();
    private final UUID runId = UUID.randomUUID();
    private final List<CraftRestockResult> saved = new ArrayList<>();

    private static ContainerTarget chest(int x) { return new ContainerTarget(new BlockPosition(x,64,0),"chest"); }
    private static int limit(String key) { return ItemIdentity.isBox(key) ? 1 : PRODUCT.equals(key) ? 16 : 64; }
    private static Recipe recipe(String input, String result, int count, String returned) {
        var remainder = Optional.ofNullable(returned).map(key -> new Amount(key,1));
        return new Recipe(Layout.SHAPED,1,1,Map.of(0,new Slot(Map.of(input,remainder))),new Amount(result,count));
    }
    private static final NavigationPort NAV = new NavigationPort() {
        public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
        public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
        public void cancel() { throw new AssertionError(); }
    };

    private CraftRestockRound round(int max) {
        return new CraftRestockRound(runId,new CraftRestockConfig(List.of(),List.of(),null,null,null,null,null,null,
                max,null,null),world,saved::add);
    }

    private CraftRestockResult finish(TaskModuleExecutor round, TaskModuleState expected) {
        for (int i=0; i<3000; i++) {
            var r = round.tick();
            if (ClassificationTransfers.pending(r)) continue;
            assertEquals(expected,r.state(),r.message());
            assertTrue(round.safeToStop());
            assertSame(r,round.tick());
            assertEquals(1,saved.size());
            assertEquals(runId,saved.getFirst().runId());
            return saved.getFirst();
        }
        throw new AssertionError("补货未结束 " + world.events);
    }

    private void multilevel() {
        world.target(PRODUCT,BOX_TARGET,3);
        world.book(recipe(RAW,"intermediate",9,null),recipe("intermediate",PRODUCT,3,null));
        world.box(SOURCE,Map.of(RAW,16));
        world.box(SOURCE,Map.of(RAW,16));
    }

    @Test void realPlanReusesTheEmptiedSourceBoxAndSavesOnlyTheDeliveredBox() {
        multilevel();
        var round = round(1);
        assertEquals(TaskModuleState.RUNNING,round.start().state());
        var inspecting = round.tick();
        assertEquals(TaskModuleState.WAITING,inspecting.state());
        assertTrue(inspecting.message().contains("盘点目标箱"));
        assertTrue(saved.isEmpty());
        var result = finish(round,TaskModuleState.SUCCEEDED);
        assertEquals(List.of(1),world.plannedGaps);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertTrue(result.usedMultiLevelCrafting());
        assertTrue(result.reachedBoxLimit());
        assertEquals(1,result.reusedSourceBoxes());
        assertEquals(List.of(Map.of(PRODUCT,BOX_SIZE)),world.boxesAt(BOX_TARGET));
        assertEquals(List.of(Map.of(RAW,16)),world.boxesAt(SOURCE));
        assertFalse(world.events.contains("supply"));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
    }

    @Test void unknownSmallGapMissingRecipeAndMissingMaterialsSkipOnlyTheirItem() {
        world.target("unknown",chest(11),27);
        world.unreadable.add(chest(11));
        world.target("small",chest(12),26);
        world.target("no_recipe",chest(13),27);
        world.target("short",chest(14),27);
        multilevel();
        world.book(recipe("absent","short",1,null),recipe(RAW,"intermediate",9,null),
                recipe("intermediate",PRODUCT,3,null));
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        var skips = result.skippedTargets();
        assertEquals(List.of("unknown","small","no_recipe","short"),skips.stream()
                .map(CraftRestockResult.SkippedTarget::itemId).toList());
        assertTrue(skips.get(0).reason().contains("库存未知"));
        assertTrue(skips.get(1).reason().contains("不足 1 盒"));
        assertTrue(skips.get(2).reason().contains("配方"));
        assertTrue(skips.get(3).reason().contains("原料不足"));
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
    }

    @Test void partialTopUpPreservesBothTargetsOriginalStock() {
        multilevel();
        world.slots.put(BOX_TARGET,2);
        world.box(BOX_TARGET,Map.of(PRODUCT,32));
        world.box(BOX_TARGET,Map.of(PRODUCT,232));
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertEquals(List.of(264,432),world.boxesAt(BOX_TARGET).stream()
                .map(box -> box.get(PRODUCT)).sorted().toList());
        assertTrue(world.ground.isEmpty());
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
    }

    private void mixedSource() {
        world.target(PRODUCT,TARGET,54);
        world.book(recipe(RAW,PRODUCT,10,"bucket"));
        world.box(SOURCE,Map.of(RAW,44,"other",1));
        world.at(SOURCE).put(RAW,1);
        world.at(SUPPLY).put(EMPTY,1);
    }

    @Test void oneAvailablePackingBoxCanShuttleTwoLooseDeliveries() {
        world.target(PRODUCT,TARGET,54);
        world.book(recipe(RAW,PRODUCT,16,null));
        world.at(SOURCE).put(RAW,54);
        world.at(SUPPLY).put(EMPTY,1);
        var result = finish(round(2),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,2),result.restockedBoxes());
        assertTrue(result.reachedBoxLimit());
        assertEquals(List.of(2,1,1),world.plannedGaps);
        assertEquals(Map.of(PRODUCT,2*BOX_SIZE),world.at(TARGET));
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
        assertTrue(world.bag.isEmpty());
    }

    @Test void routesOnlyConfirmedRemaindersAcrossFourDestinationsAndReturnsLoans() {
        mixedSource();
        for (var t : List.of(TARGET,ROBOT,OVERFLOW)) {
            world.capacity.put(t,Map.of(PRODUCT,t.equals(TARGET) ? BOX_SIZE+2 : 2,"bucket",2));
        }
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertEquals(new CraftRestockResult.Destinations(Map.of(PRODUCT,2),Map.of(PRODUCT,2),
                Map.of(PRODUCT,2),Map.of(PRODUCT,2)),result.surplus());
        assertEquals(new CraftRestockResult.Destinations(Map.of("bucket",2),Map.of("bucket",2),
                Map.of("bucket",2),Map.of("bucket",38)),result.byproducts());
        assertEquals(Map.of(PRODUCT,2,"bucket",38),world.bag);
        assertEquals(Map.of(PRODUCT,BOX_SIZE+2,"bucket",2),world.at(TARGET));
        assertEquals(Map.of(PRODUCT,2,"bucket",2),world.at(ROBOT));
        assertEquals(Map.of(PRODUCT,2,"bucket",2),world.at(OVERFLOW));
        assertEquals(List.of(Map.of(RAW,1,"other",1)),world.boxesAt(SOURCE));
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
        assertTrue(world.ground.isEmpty());
    }

    @Test void earlyByproductsCannotUseTheLastSlotsReservedForTheProduct() {
        mixedSource();
        world.slots.put(TARGET,27);
        var result = finish(round(1),TaskModuleState.SUCCEEDED);
        assertEquals(Map.of(PRODUCT,1),result.restockedBoxes());
        assertEquals(Map.of(PRODUCT,BOX_SIZE),world.at(TARGET));
        assertEquals(Map.of("bucket",44),result.byproducts().robotWarehouse());
        assertEquals(Map.of(PRODUCT,8),result.surplus().robotWarehouse());
    }

    @Test void cancellationRecoversEveryPlacedBoxBeforeReturningLooseMaterialsAndLoans() {
        mixedSource();
        var round = round(1);
        for (int i=0; i<100 && world.bag.getOrDefault(RAW,0)==0; i++) round.tick();
        assertTrue(world.bag.getOrDefault(RAW,0)>0);
        assertEquals(2,world.ground.size());
        int looseAtSourceAfterReturn = world.at(SOURCE).getOrDefault(RAW,0) + world.bag.get(RAW);
        var remainingLoan = world.ground.values().stream().filter(box -> box.containsKey("other"))
                .findFirst().map(Map::copyOf).orElseThrow();
        int before = world.events.size();
        round.requestStop();
        assertFalse(round.safeToStop());
        var result = finish(round,TaskModuleState.SUCCEEDED);
        assertEquals(List.of("recover","recover"),world.events.subList(before,before+2));
        assertTrue(world.ground.isEmpty());
        assertTrue(world.bag.isEmpty());
        assertEquals(looseAtSourceAfterReturn,world.at(SOURCE).get(RAW));
        assertEquals(List.of(remainingLoan),world.boxesAt(SOURCE));
        assertEquals(45,looseAtSourceAfterReturn + remainingLoan.get(RAW));
        assertEquals(Map.of(EMPTY,1),world.at(SUPPLY));
        assertTrue(result.restockedBoxes().isEmpty());
        assertEquals(0,world.crafts);
    }

    @Test void uncertainCraftStopsWithGroundLocationAndNeverRepeatsTheBatch() {
        multilevel();
        world.uncertain = true;
        var result = finish(round(1),TaskModuleState.FAILED);
        assertEquals(1,world.crafts);
        assertEquals("craft",world.events.getLast());
        assertTrue(result.summary().contains("未确认 1"));
        assertTrue(result.summary().contains("待回收盒"));
        assertTrue(result.restockedBoxes().isEmpty());
    }

    @Test void unconfirmedDeliveryIsNeitherCountedNorRetried() {
        multilevel();
        world.uncertainDelivery = true;
        var round = round(1);
        var result = finish(round,TaskModuleState.FAILED);
        assertEquals("unconfirmed delivery",world.events.getLast());
        assertEquals(List.of(1),round.tick().unconfirmed().values().stream().toList());
        assertTrue(result.restockedBoxes().isEmpty());
        assertFalse(result.reachedBoxLimit());
    }

    @Test void workstationResidueAlsoStopsWithoutIssuingAnotherAction() {
        multilevel();
        world.residue = true;
        var result = finish(round(1),TaskModuleState.FAILED);
        assertEquals(1,world.crafts);
        assertEquals("craft",world.events.getLast());
        assertTrue(result.summary().contains("工位残留"));
    }

    @Test void expiredSnapshotBlocksNextPhysicalAction() {
        multilevel();
        var round = round(1);
        for (int i=0; i<100 && world.ground.isEmpty(); i++) round.tick();
        assertFalse(world.ground.isEmpty());
        int before = world.events.size();
        world.book(recipe(RAW,PRODUCT,1,null));
        assertTrue(finish(round,TaskModuleState.FAILED).summary().contains("快照已失效"));
        assertEquals(before,world.events.size());
    }

    @Test void standardFactoryForwardsParametersAndPersistsUnderTheTaskId() {
        multilevel();
        var regs = TaskModuleRuntimeRegistry.unavailablePorts(NAV);
        var workspace = new TaskRunWorkspace();
        UUID taskId = UUID.randomUUID();
        workspace.configureAnomalies(null,taskId,"补货",runId,"",null);
        var port = new StorageAutomationPort() {
            public TaskModuleExecutor deposit(TaskExecutionContext c, ContainerTarget t, Map<String,Integer> items) {
                throw new AssertionError();
            }
            public TaskModuleExecutor cleanup(TaskExecutionContext c) { throw new AssertionError(); }
            public TaskModuleExecutor craftRestock(TaskExecutionContext c, CraftRestockConfig config,
                    Consumer<CraftRestockResult> save) {
                assertEquals(1,config.maxBoxes());
                return new CraftRestockRound(c.workspace().runId(),config,world,save);
            }
        };
        var context = new TaskExecutionContext(NAV,regs.droppedItems(),regs.containerRegions(),regs.containerTransfers(),
                regs.containerWithdrawals(),regs.containerInspections(),regs.categoryMarkerCache(),regs.foodConsumption(),
                regs.categoryZones(),Map.of(),Map.of(),Map.of(),workspace,regs.inventory(),port);
        var factory = StandardTaskModuleFactories.create((id,result) -> {
            assertEquals(taskId,id);
            saved.add(result);
        }).stream().filter(f -> f.moduleId().equals(TaskDefinition.AUTO_CRAFT_RESTOCK)).findFirst().orElseThrow();
        var step = TaskStep.action(UUID.randomUUID(),factory.moduleId(),Map.of("maxBoxes","1",
                "targetRefs","[\"category-zone:" + UUID.randomUUID() + "\"]",
                "sources","[{\"kind\":\"ROBOT_WAREHOUSE\"}]","workAreaRef","region:" + UUID.randomUUID()));
        var executor = factory.create(step,context);
        executor.start();
        assertEquals(Map.of(PRODUCT,1),finish(executor,TaskModuleState.SUCCEEDED).restockedBoxes());
    }

    /** Each game action changes physical stock on its final tick, independently of the round's ownership ledger. */
    private static final class World implements RestockWork {
        final List<Target> targets = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        final List<Integer> plannedGaps = new ArrayList<>();
        final Map<ContainerTarget,Map<String,Integer>> chests = new HashMap<>(), ground = new LinkedHashMap<>(),
                capacity = new HashMap<>();
        final Map<ContainerTarget,Integer> slots = new HashMap<>();
        final Map<String,Map<String,Integer>> contents = new HashMap<>();
        final Map<String,Integer> bag = new LinkedHashMap<>();
        final Set<ContainerTarget> unreadable = new HashSet<>();
        CraftingRecipeSnapshot book;
        int nextBox, crafts;
        boolean uncertain, residue, uncertainDelivery;

        Map<String,Integer> at(ContainerTarget t) { return chests.computeIfAbsent(t,k -> new LinkedHashMap<>()); }
        void target(String key, ContainerTarget t, int size) {
            targets.add(new Target(UUID.randomUUID(),key,limit(key),List.of(new RestockTargets.Candidate(key,limit(key),t,false))));
            slots.put(t,size);
        }
        void book(Recipe... recipes) { book = new CraftingRecipeSnapshot(book==null ? 1 : book.generation()+1,List.of(recipes),List.of()); }
        String identity(Map<String,Integer> items) {
            if (items.isEmpty()) return EMPTY;
            String key = EMPTY + "#s" + (++nextBox) + "@" + ItemIdentity.boxContentsCategory(items.keySet());
            contents.put(key,Map.copyOf(items));
            return key;
        }
        void box(ContainerTarget t, Map<String,Integer> items) { at(t).put(identity(items),1); }
        List<Map<String,Integer>> boxesAt(ContainerTarget t) {
            return at(t).keySet().stream().filter(ItemIdentity::isBox).map(contents::get).toList();
        }
        public List<Target> targets() { return targets; }
        public int stackLimit(String key) { return limit(key); }
        public Set<WorkstationType> stations() { return Set.of(WorkstationType.CRAFTING_TABLE); }
        public List<ContainerTarget> sources() { return List.of(SOURCE); }
        public List<ContainerTarget> supplies() { return List.of(SUPPLY); }
        public List<ContainerTarget> robots() { return List.of(ROBOT); }
        public List<ContainerTarget> overflow() { return List.of(OVERFLOW); }
        public CraftingRecipeSnapshot recipes() { return book; }

        TaskModuleExecutor action(String name, Runnable commit) {
            return new TaskModuleExecutor() {
                boolean committed;
                public TaskModuleResult start() { return TaskModuleResult.waiting(name); }
                public TaskModuleResult tick() {
                    assertFalse(committed,"重复执行 " + name);
                    committed = true;
                    events.add(name);
                    commit.run();
                    return TaskModuleResult.succeeded(name);
                }
                public void cancel() {}
            };
        }

        public TaskModuleExecutor inspect(List<ContainerTarget> targets, Consumer<Map<BlockPosition,RestockStock>> done) {
            return action("inspect",() -> {
                var reads = new HashMap<BlockPosition,RestockStock>();
                for (var t : targets) if (!unreadable.contains(t)) {
                    var stacks = new ArrayList<RestockStock.Stack>();
                    at(t).forEach((key,n) -> {
                        for (int left=n; left>0; left-=limit(key)) stacks.add(new RestockStock.Stack(key,
                                Math.min(limit(key),left),limit(key),contents.getOrDefault(key,Map.of())));
                    });
                    reads.put(t.physicalPosition(),new RestockStock(slots.getOrDefault(t,54),stacks));
                }
                done.accept(reads);
            });
        }
        public RestockPacking.Plan plan(RestockTargets.Gap gap, RestockSources.Ledger stock, CraftingRecipeSnapshot book) {
            plannedGaps.add(gap.boxes());
            var module = new CraftingModule(() -> book,NAV,new PlayerInventoryManager(Optional::empty),
                    req -> { throw new AssertionError(); },CraftRestockRoundTest::limit);
            return RestockPacking.plan(module,book,stations(),gap.item(),gap.boxes(),stock,
                    new RestockPacking.Space(27,2,18),CraftRestockRoundTest::limit);
        }
        static void change(Map<String,Integer> items, String key, int delta) {
            int n = items.getOrDefault(key,0)+delta;
            assertTrue(n>=0,() -> "超出实存 " + key + " " + items);
            if (n==0) items.remove(key); else items.put(key,n);
        }
        public TaskModuleExecutor borrow(ContainerTarget from, String key) {
            return action("borrow",() -> { change(at(from),key,-1); change(bag,key,1); });
        }
        public TaskModuleExecutor giveBack(ContainerTarget to, String key) {
            return action("return",() -> { change(bag,key,-1); change(at(to),key,1); });
        }
        public TaskModuleExecutor supply(List<ContainerTarget> from, int n, Consumer<Map<String,Integer>> done) {
            return action("supply",() -> {
                change(at(from.getFirst()),EMPTY,-n);
                change(bag,EMPTY,n);
                done.accept(Map.of(EMPTY,n));
            });
        }
        public TaskModuleExecutor place(String key, Consumer<PlacedBox> done) {
            return action("place",() -> {
                change(bag,key,-1);
                var t = chest(1000+(++nextBox));
                ground.put(t,new LinkedHashMap<>(contents.getOrDefault(key,Map.of())));
                done.accept(new PlacedBox(key,t,"world",null));
            });
        }
        public TaskModuleExecutor recover(PlacedBox box, Consumer<RecoveredBox> done) {
            return action("recover",() -> {
                var items = ground.remove(box.target());
                assertNotNull(items);
                var key = identity(items);
                change(bag,key,1);
                done.accept(new RecoveredBox(box.handle(),key,items));
            });
        }
        public TaskModuleExecutor take(ContainerTarget from, String key, int n, IntConsumer done) {
            return action("take",() -> {
                change(ground.getOrDefault(from,at(from)),key,-n);
                change(bag,key,n);
                done.accept(n);
            });
        }
        public TaskModuleExecutor deposit(List<ContainerTarget> targets, String key, int n, IntConsumer done) {
            if (uncertainDelivery && targets.contains(BOX_TARGET)) {
                return MinecraftRestockWork.settled(action("unconfirmed delivery",() -> done.accept(0)),
                        r -> TaskModuleResult.unconfirmed("箱内数量待核对",Map.of(key,n)));
            }
            return action("deposit",() -> {
                int left = n;
                for (var t : targets) {
                    var stock = ground.getOrDefault(t,at(t));
                    int max = capacity.getOrDefault(t,Map.of()).getOrDefault(key,Integer.MAX_VALUE);
                    int moved = Math.min(left,max-stock.getOrDefault(key,0));
                    change(stock,key,moved);
                    change(bag,key,-moved);
                    left-=moved;
                }
                done.accept(n-left);
            });
        }
        public TaskModuleExecutor craft(CraftingRecipeSnapshot snapshot, CraftingPlan plan, Consumer<CraftingExecutionResult> done) {
            assertSame(book,snapshot);
            return action("craft",() -> {
                crafts++;
                if (uncertain || residue) {
                    var residues = residue ? List.of(new WorkstationInteractionResult.Residue(0,RAW,1))
                            : List.<WorkstationInteractionResult.Residue>of();
                    done.accept(new CraftingExecutionResult(CraftingExecutionResult.State.FAILED,"待核对",0,0,
                            uncertain ? 1 : 0,Map.of(),Map.of(),Map.of(),residues));
                    return;
                }
                var inputs = new HashMap<String,Long>();
                var outputs = new HashMap<String,Long>();
                long count = 0;
                for (var step : plan.steps()) {
                    count+=step.crafts();
                    step.inputs().values().forEach(k -> {
                        change(bag,k,-step.crafts());
                        inputs.merge(k,(long)step.crafts(),Long::sum);
                    });
                    var key = step.resultPerCraft().itemKey();
                    change(bag,key,Math.toIntExact(step.produced()));
                    outputs.merge(key,step.produced(),Long::sum);
                    step.returned().forEach((k,v) -> change(bag,k,Math.toIntExact(v)));
                }
                done.accept(new CraftingExecutionResult(CraftingExecutionResult.State.SUCCEEDED,"完成",
                        plan.steps().size(),count,0,inputs,outputs,plan.returned(),List.of()));
            });
        }
    }
}
