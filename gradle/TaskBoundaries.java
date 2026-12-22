import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.tools.ToolProvider;

/** Check the actual player entry points, including the client bridges, before compilation or packaging. */
public final class TaskBoundaries {
    private static final Map<String, String> goals = Map.of(
            "AUTO_EAT", "AutoEatRound", "DROPPED_ITEM_PICKUP", "DroppedItemPickupRound",
            "MOVE_TO_COORDINATE", "MoveToCoordinateModule", "ORGANIZE_CATEGORY_ZONES", "OrganizeCategoryZonesTask",
            "CLASSIFY_ITEMS", "classifyItems", "COLLECT_SCHEMATIC_MATERIALS", "collectMaterials",
            "REFRESH_CONTAINER_CACHE", "refreshContainerCache", "AUTO_CRAFT_RESTOCK", "craftRestock");
    private static final Set<String> entries = Set.of("GoalBinding", "GoalExecution", "AutoEatRound",
            "DroppedItemPickupRound", "OrganizeCategoryZonesTask", "CraftRestockRound",
            "IndependentClassification", "MaterialCollection");
    private static final Set<String> bridges = Set.of("classifyItems", "collectMaterials",
            "refreshContainerCache", "craftRestock");
    private static final Set<String> calls = Set.of(
            "super", "this", "parameters", "get", "getOrDefault", "request", "parse", "parseInt", "valueOf",
            "parseBoolean", "toString", "systemUTC", "ofSeconds", "location", "readTargets", "of", "from",
            "fromParameters", "name", "equals", "moduleId", "storageAutomation", "workspace", "taskId", "runId",
            "diagnostics", "recordRestockResult", "report", "accept", "cleanupPolicy", "destinationRef",
            "targets", "markerOnly", "smartRefresh", "dimension", "identifier", "warehouseManagement",
            "shulkerOperations", "placementConstraints", "storagePolicy", "packingArea", "taskStorage",
            "fallbackPackingPosition", "maxBoxes", "totalBoxes", "continuous", "boxStages", "refreshOnStart",
            "nanoTime", "overflowTargets", "unclassifiableTarget", "target", "ref", "mode", "stream", "map",
            "toList", "delivery", "create", "requireNonNull", "selectOrganization", "organizationInspector",
            "organize", "start", "tick", "requestStop", "safeToStop",
            "cancel", "requestYield", "yielded", "resume", "resumeTurn", "resumeAfterFood", "delayTicks",
            "restartOnResume", "requestFoodPause", "pausedForFood", "needsSiteCheck");
    private static final Set<String> constructors = Set.of(
            "IllegalArgumentException", "IllegalStateException", "FoodConsumption", "FoodConsumption.Request",
            "GroundCollection", "GroundCollection.Request", "WarehouseZoneOrganization", "WarehouseZoneOrganization.Request",
            "WarehouseReplenishment", "WarehouseReplenishment.Policy", "WarehouseFulfillment",
            "WarehouseDeliveryPolicy", "WarehouseDeliveryPolicy.Pause", "WarehouseDeliveryPolicy.Labels",
            "WarehouseDeliveryPolicy.Target", "WarehouseDelivery.Request", "WorldScanModule", "MinecraftRestockWork",
            "IndependentClassification", "MaterialCollection", "CraftRestockRound", "ContainerInventoryRefresh",
            "MinecraftContainerCacheRefresh");

    private static String call(MethodInvocationTree invocation) {
        var select = invocation.getMethodSelect();
        return select instanceof MemberSelectTree m ? m.getIdentifier().toString() : select.toString();
    }

    public static void main(String[] args) throws Exception {
        var root = Path.of(args[0]);
        var files = new ArrayList<Path>();
        try (var stream = Files.walk(root)) {
            stream.filter(p -> p.toString().endsWith(".java")).forEach(files::add);
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        var seen = new HashSet<String>();
        var bound = new HashSet<String>();
        var wired = new HashSet<String>();
        try (var manager = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8)) {
            var task = (JavacTask) compiler.getTask(null, manager, null, List.of("-proc:none"), null,
                    manager.getJavaFileObjectsFromPaths(files));
            var positions = Trees.instance(task).getSourcePositions();
            for (var unit : task.parse()) {
                var filename = Path.of(unit.getSourceFile().toUri()).getFileName().toString();
                var declarations = unit.getPackageName() != null
                        && unit.getPackageName().toString().startsWith("dev.stowling.v2.tasks");
                new TreeScanner<Void, String>() {
                    void reject(Tree node, String detail) {
                        long line = unit.getLineMap().getLineNumber(positions.getStartPosition(unit, node));
                        throw new IllegalStateException(filename + ":" + line + " 任务越权，" + detail
                                + "。任务只能提交目标、配置和允许范围，业务判断请交给模块。");
                    }

                    public Void visitClass(ClassTree type, String parent) {
                        String name = type.getSimpleName().toString();
                        if (declarations || name.equals("TaskGoal")) {
                            if (!name.equals("TaskGoal") || type.getKind() != Tree.Kind.ENUM)
                                reject(type, "任务目录只允许声明目标");
                            var ids = new HashSet<String>();
                            for (var member : type.getMembers()) {
                                if (!(member instanceof VariableTree v && v.getInitializer() instanceof NewClassTree init
                                        && init.getArguments().isEmpty() && init.getClassBody() == null))
                                    reject(member, "目标不能持有运行状态或执行代码");
                                ids.add(((VariableTree) member).getName().toString());
                            }
                            if (!ids.equals(goals.keySet())) reject(type, "新增任务必须登记对应模块");
                            seen.add(name);
                            return null;
                        }
                        if (entries.contains(name)) seen.add(name);
                        if (entries.contains(parent) || parent.startsWith("Warehouse")) name = parent;
                        return super.visitClass(type, name);
                    }

                    public Void visitMethod(MethodTree method, String owner) {
                        String name = method.getName().toString();
                        if ("MinecraftStorageAutomation".equals(owner) && bridges.contains(name)) {
                            wired.add(name);
                            return super.visitMethod(method, "GoalBinding");
                        }
                        return super.visitMethod(method, owner);
                    }

                    public Void visitCase(CaseTree branch, String owner) {
                        if ("GoalBinding".equals(owner)) {
                            var body = branch.getBody();
                            String to = body instanceof NewClassTree n ? n.getIdentifier().toString()
                                    : body instanceof MethodInvocationTree m ? call(m) : "";
                            String id = branch.getExpressions().size() == 1 ? branch.getExpressions().getFirst().toString() : "";
                            if (!to.equals(goals.get(id)) || !bound.add(id)) reject(branch, "每个目标只能直接提交给登记的模块");
                        }
                        return super.visitCase(branch, owner);
                    }

                    public Void scan(Tree node, String owner) {
                        if (node != null && owner != null && entries.contains(owner)) {
                            if (node instanceof MethodInvocationTree m && !calls.contains(call(m))
                                    && !(owner.equals("GoalBinding") && bridges.contains(call(m))))
                                reject(node, "不能调用 " + m.getMethodSelect());
                            if (node instanceof NewClassTree n && !constructors.contains(n.getIdentifier().toString())
                                    && !(owner.equals("GoalBinding") && goals.containsValue(n.getIdentifier().toString())))
                                reject(node, "不能创建 " + n.getIdentifier());
                            if (node instanceof MemberReferenceTree ref
                                    && !Set.of("target", "nanoTime", "scan").contains(ref.getName().toString()))
                                reject(node, "不能引用 " + ref);
                            switch (node.getKind()) {
                                case FOR_LOOP, ENHANCED_FOR_LOOP, WHILE_LOOP, DO_WHILE_LOOP, TRY, SWITCH,
                                        MULTIPLY, REMAINDER, PLUS_ASSIGNMENT, MINUS_ASSIGNMENT ->
                                        reject(node, "入口不能安排循环、计算数量或接管失败处理");
                                default -> {}
                            }
                        }
                        if (node instanceof IdentifierTree id && owner != null && (owner.startsWith("Warehouse")
                                || owner.equals("FoodConsumption") || owner.equals("GroundCollection"))
                                && Set.of("TaskStep", "TaskDefinition", "ConfigValidator", "TaskGoal",
                                        "CraftRestockConfig", "AutoEatOptions").contains(id.getName().toString()))
                            reject(node, "通用模块不能依赖任务配置 " + id);
                        return super.scan(node, owner);
                    }
                }.scan(unit, "");
            }
        }
        if (!bound.equals(goals.keySet()) || !seen.containsAll(entries) || !seen.contains("TaskGoal")
                || !wired.equals(bridges)) throw new IllegalStateException("任务入口或模块绑定缺失，请检查任务边界");
    }
}
