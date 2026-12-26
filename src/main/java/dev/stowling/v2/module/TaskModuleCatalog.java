package dev.stowling.v2.module;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.ModuleDefinition;
import dev.stowling.v2.model.ModuleParameter;
import dev.stowling.v2.model.TaskModuleKind;
import dev.stowling.v2.model.TaskModuleLevel;
import dev.stowling.v2.model.TaskTriggerType;
import java.util.List;

public final class TaskModuleCatalog {
    private static final List<ModuleDefinition> MODULES = List.of(
            action(dev.stowling.v2.model.UnstackableZoneRouting.MODULE,
                    "处理不可堆叠区域余物", "使用该分类区的专属溢出配置。", List.of(
                            reference(ConfigValidator.CACHE_LOCATION_REF,
                                    "物品来源", "resource-reference", true),
                            reference(ConfigValidator.CATEGORY_ZONE_REF,
                                    "分类区", "category-zone-reference", true))),
            action(dev.stowling.v2.model.EmptyBoxWarehousePolicy.SETTLE_MODULE,
                    "归还分类空盒", "按物品来源的保留上限，将多余空盒归还空盒仓库。", List.of()),
            listener(
                    TaskTriggerType.DROPPED_ITEMS.name(),
                    "掉落物监听器",
                    "监听坐标点或区域范围内的掉落物并按优先级创建目标任务。",
                    List.of(
                            triggerTarget(),
                            triggerPriority(),
                            triggerInterval(),
                            triggerCooldown(),
                            reference(
                                    ConfigValidator.COORDINATE_ID,
                                    "检测坐标",
                                    "coordinate-reference",
                                    false
                            ),
                            reference(
                                    ConfigValidator.REGION_ID,
                                    "检测区域",
                                    "region-reference",
                                    false
                            ),
                            text(ConfigValidator.ITEM_FILTER, "物品过滤", false)
                    )
            ),
            listener(
                    TaskTriggerType.FOOD_LEVEL_AT_OR_BELOW.name(),
                    "饱食度监听器",
                    "饱食度达到阈值时按优先级创建目标任务。",
                    List.of(
                            triggerTarget(),
                            triggerPriority(),
                            triggerInterval(),
                            triggerCooldown(),
                            integer(
                                    ConfigValidator.FOOD_LEVEL_THRESHOLD,
                                    "饱食度阈值",
                                    true,
                                    0,
                                    20,
                                    "18"
                            )
                    )
            ),
            listener(
                    TaskTriggerType.CACHE_UPDATED.name(),
                    "缓存更新监听器",
                    "缓存区域收到物品后按优先级创建目标任务。",
                    List.of(
                            triggerTarget(),
                            triggerPriority(),
                            triggerInterval(),
                            triggerCooldown(),
                            reference(
                                    ConfigValidator.CACHE_REGION_ID,
                                    "缓存区域",
                                    "region-reference",
                                    true
                            )
                    )
            ),
            action(ConfigValidator.PACK_OVERFLOW, "打包溢出物品",
                    "把分类目标装不下的物品送往公共溢出设施。",
                    List.of(reference(ConfigValidator.REGION_REF, "缓存区域", "region-reference",
                            false))),
            action(ConfigValidator.ROBOT_WAREHOUSE, "机器人仓库",
                    "溢出物品全部盒装，无序混放在普通区域；机器人记录位置，无需人工分类整理。",
                    List.of(reference(ConfigValidator.REGION_REF, "缓存区域", "region-reference",
                            false), reference(ConfigValidator.TARGET_REF, "机器人仓库区域",
                                    "resource-reference", false),
                            booleanParameter("mixedBoxes", "杂盒储存", false))),
            action(dev.stowling.v2.model.ClassificationRemainderPolicy.MODULE,
                    "不可分类与溢出存放", "分类结束后将指定类型的剩余物品送往所选位置。",
                    List.of(reference(ConfigValidator.CACHE_LOCATION_REF, "物品来源",
                            "resource-reference", true),
                            reference(ConfigValidator.TARGET_REF, "存放位置",
                                    "resource-reference", true),
                            text(dev.stowling.v2.model.ClassificationRemainderPolicy.KIND,
                                    "剩余物品类型", true))),
            action(
                    ConfigValidator.CONTAINER_INTERACTION,
                    "容器交互",
                    "打开指定容器，或存取指定数量的物品并返回实际结果。",
                    List.of(select("operation", "操作", true, List.of("OPEN", "DEPOSIT", "WITHDRAW")),
                            reference(ConfigValidator.TARGET_REF, "容器", "coordinate-output-reference", true),
                            text("itemId", "物品 ID", false),
                            integer("count", "数量", false, 1, Integer.MAX_VALUE, null))
            ),
            action(
                    ConfigValidator.MOVE_TO_COORDINATE,
                    "移动到坐标",
                    "移动到已保存坐标、输出位置或手动输入的 X/Y/Z；目标引用与手动坐标二选一。",
                    List.of(
                            reference(
                                    ConfigValidator.TARGET_REF,
                                    "目标",
                                    "coordinate-reference",
                                    false
                            ),
                            integer(
                                    ConfigValidator.X,
                                    "X 坐标",
                                    false,
                                    Integer.MIN_VALUE,
                                    Integer.MAX_VALUE,
                                    null
                            ),
                            integer(
                                    ConfigValidator.Y,
                                    "Y 坐标",
                                    false,
                                    Integer.MIN_VALUE,
                                    Integer.MAX_VALUE,
                                    null
                            ),
                            integer(
                                    ConfigValidator.Z,
                                    "Z 坐标",
                                    false,
                                    Integer.MIN_VALUE,
                                    Integer.MAX_VALUE,
                                    null
                            )
                    )
            ),
            action(ConfigValidator.DROPPED_ITEM_PICKUP, "掉落物拾取", "拾取掉落物并存入全部未锁定物品。",
                    List.of(reference(ConfigValidator.AREA_REF, "检测位置", "area-reference", true),
                            reference(ConfigValidator.CACHE_LOCATION_REF, "存入位置", "area-reference", true),
                            integer(ConfigValidator.PICKUP_RADIUS, "拾取半径", false, 1, 64, null),
                            reference(ConfigValidator.TASK_REF, "后续任务", "task-reference", false),
                            integer(ConfigValidator.CREATE_DELAY_SECONDS, "后续任务延时（秒）", false, 0, 86400, null),
                            booleanParameter(ConfigValidator.CACHE_PACKING_ENABLED, "开启缓存区打包", false),
                            integer(ConfigValidator.CACHE_PACKING_THRESHOLD_PERCENT, "打包触发比例（%）", false, 1, 100, "80"),
                            select(ConfigValidator.CACHE_PACKING_MODE, "打包方式", false, List.of("SAME_ITEM", "MIXED_ITEM"), "SAME_ITEM"),
                            reference(ConfigValidator.EMPTY_BOX_SOURCE_REF, "空盒位置", "area-reference", false))),
            action(
                    ConfigValidator.COLLECT_DROPPED_ITEMS,
                    "收集掉落物",
                    "收集坐标半径或区域内的掉落物。",
                    List.of(
                            reference(
                                    ConfigValidator.AREA_REF,
                                    "收集范围",
                                    "area-reference",
                                    true
                            ),
                            text(ConfigValidator.ITEM_FILTER, "物品过滤", false),
                            integer(
                                    ConfigValidator.TIMEOUT_SECONDS,
                                    "超时秒数",
                                    false,
                                    0,
                                    86_400,
                                    null
                            )
                    )
            ),
            action(
                    ConfigValidator.SCAN_CONTAINERS_IN_REGION,
                    "扫描区域容器",
                    "扫描区域内的容器并产生容器输出。",
                    List.of(
                            reference(
                                    ConfigValidator.REGION_REF,
                                    "扫描区域",
                                    "region-reference",
                                    true
                            ),
                            text(ConfigValidator.CONTAINER_TYPES, "容器类型", false),
                            integer(
                                    ConfigValidator.MAX_VOLUME,
                                    "最大扫描体积",
                                    false,
                                    1,
                                    1_048_576,
                                    null
                            ),
                            booleanParameter(
                                    ConfigValidator.SCAN_CONTENTS, "盘点容器库存", false
                            )
                    )
            ),
            action(
                    ConfigValidator.RESOLVE_CONTAINER_CATEGORIES,
                    "解析容器分类",
                    "解析分类区并产生目标容器分类输出。",
                    List.of(reference(
                            ConfigValidator.CATEGORY_ZONE_REF,
                            "分类区",
                            "category-zone-reference",
                            true
                    ))
            ),
            action(
                    ConfigValidator.RESOLVE_UNSTACKABLE_STORAGE,
                    "解析不可堆叠储存",
                    "从已盘点的缓存按实际堆叠上限识别单件物品，关联储存区域。",
                    List.of(
                            reference(ConfigValidator.REGION_REF,
                                    "不可堆叠储存区", "region-reference", true),
                            text(ConfigValidator.CONTAINER_TYPES, "容器类型", false)
                    )
            ),
            action(
                    ConfigValidator.SORT_UNSTACKABLE_ITEMS,
                    "分类不可堆叠物品",
                    "从缓存区域取出不可堆叠物品并移入指定区域，排除潜影盒。",
                    List.of(
                            reference(ConfigValidator.REGION_REF,
                                    "缓存区域", "region-reference", true),
                            reference(ConfigValidator.TARGET_REF,
                                    "储存区域", "region-reference", true)
                    )
            ),
            action(
                    ConfigValidator.SELECT_CONTAINER,
                    "选择容器",
                    "从当前容器输出中选择一个容器。",
                    List.of(booleanParameter(
                            "resetCacheHasMore",
                            "重置剩余物品状态",
                            false
                    ))
            ),
            action(
                    ConfigValidator.WITHDRAW_ITEMS,
                    "取出物品",
                    "从目标容器取出符合来源条件的物品。",
                    List.of(
                            reference(
                                    ConfigValidator.TARGET_REF,
                                    "目标容器",
                                    "container-reference",
                                    true
                            ),
                            select(
                                    ConfigValidator.ITEM_SOURCE,
                                    "物品来源",
                                    true,
                                    List.of("classified")
                            )
                    )
            ),
            action(
                    ConfigValidator.SELECT_STORAGE_TARGET,
                    "选择储存目标",
                    "从分类输出中选择一个储存容器。",
                    List.of()
            ),
            action(
                    ConfigValidator.DEPOSIT_ITEMS_TO_CONTAINERS,
                    "存入物品",
                    "把指定来源的物品存入目标容器。",
                    List.of(
                            reference(
                                    ConfigValidator.TARGET_REF,
                                    "目标容器",
                                    "container-reference",
                                    true
                            ),
                            select(
                                    ConfigValidator.ITEM_SOURCE,
                                    "物品来源",
                                    true,
                                    List.of("collected", "carried", "managed")
                            )
                    )
            ),
            action(dev.stowling.v2.model.AutoClassifyDefinition.CLASSIFICATION_MODULE, "独立分类",
                    "盘点待分类区与未锁定背包，识别目标分类区。", List.of(
                            reference(ConfigValidator.CACHE_LOCATION_REF, "待分类区", "resource-reference", true),
                            text(dev.stowling.v2.model.ContainerCacheRefresh.TARGET_REFS, "分类区列表", true),
                            refreshSwitch("sourceBoxPreprocessingEnabled", "待分类区整盒预处理", false),
                            reference(ConfigValidator.TASK_REF, "后续整理任务", "task-reference", false),
                            integer(ConfigValidator.CREATE_DELAY_SECONDS, "整理任务延时（秒）", false, 0, 86400, null))),
            action(dev.stowling.v2.model.TaskDefinition.ORGANIZE_ZONES, "整理分类区",
                    "提交整理范围和策略，由仓库模块选箱、全局路线规划安排访问顺序、整理模块按现场状态完成整理。", List.of(
                            booleanParameter("allZones", "全部分类区", false),
                            booleanParameter("cachedOnly", "仅整理缓存异常箱子", false),
                            text("targetRefs", "分类区和文件夹", false),
                            reference("overflowRef", "溢出区", "resource-reference", false),
                            reference("emptyBoxRef", "空盒仓库", "resource-reference", false))),
            action(
                    dev.stowling.v2.model.ContainerCacheRefresh.MODULE,
                    "刷新缓存",
                    "前往选区并打开容器，刷新库存与识别区标记。",
                    List.of(
                            reference(ConfigValidator.TARGET_REF, "选区",
                                    "region-category-zone-reference", false),
                            text(dev.stowling.v2.model.ContainerCacheRefresh.TARGET_REFS,
                                    "选区列表", false),
                            refreshSwitch("chests", "箱子", true),
                            refreshSwitch("barrels", "木桶", true),
                            refreshSwitch("shulkerBoxes", "潜影盒", true),
                            refreshSwitch("otherContainers", "其他容器", false),
                            refreshSwitch("categoryStorageOnlyEnabled", "分类区仅刷新储存容器", false),
                            refreshSwitch("smartRefresh", "自适应缓存", false),
                            refreshSwitch("multiAreaEnabled", "多选区按选择顺序刷新", false),
                            refreshSwitch("scanMarkers", "扫描识别区", false),
                            refreshSwitch("includeMarkersInInventory", "识别区物品计入库存", false)
                    )
            ),
            action(
                    dev.stowling.v2.model.TaskDefinition.AUTO_CRAFT_RESTOCK,
                    "自动合成补货",
                    "从指定来源取料，合成缺货物品，按顺序或分阶段补入目标分类区。",
                    List.of(
                            text(dev.stowling.v2.model.ContainerCacheRefresh.TARGET_REFS, "补货目标分类区列表", true),
                            text("sources", "原材料来源列表", true),
                            reference("workAreaRef", "工作区范围", "region-reference", false),
                            reference("craftingTableRef", "工作台", "coordinate-reference", false),
                            reference("craftingStandRef", "工作台站位", "coordinate-reference", false),
                            reference("stonecutterRef", "切石机", "coordinate-reference", false),
                            reference("stonecutterStandRef", "切石机站位", "coordinate-reference", false),
                            reference("boxPlacementAreaRef", "放盒空地", "region-reference", false),
                            text("boxStages", "散货补满后的累计盒数阶段", false),
                            integer("maxBoxes", "单种合成上限", false, 1, Integer.MAX_VALUE, "3"),
                            integer("totalBoxes", "每轮合成总上限", false, 1, Integer.MAX_VALUE, "9"),
                            refreshSwitch("refreshOnStart", "每次开始前刷新原料", false),
                            booleanParameter("continuous", "连续补货", false),
                            reference("emptyBoxSourceRef", "打包空盒来源", "area-reference", true),
                            reference("overflowRef", "超产溢出点", "resource-reference", false)
                    )
            ),
            action(
                    dev.stowling.v2.model.MaterialRequirements.MODULE,
                    "自动收集材料",
                    "从仓库按投影或手动清单取料并交付到指定容器或区域。",
                    List.of(
                            reference(ConfigValidator.TARGET_REF, "交付位置",
                                    "resource-reference", true),
                            text(dev.stowling.v2.model.MaterialRequirements.PARAMETER,
                                    "材料清单", true),
                            text(dev.stowling.v2.model.MaterialRequirements.DELIVERY_MODE, "交付模式", false),
                            text(dev.stowling.v2.model.MaterialRequirements.MANUAL, "手动材料", false),
                            booleanParameter(
                                    dev.stowling.v2.model.MaterialRequirements.BOXED_DELIVERY,
                                    "按潜影盒交付", false),
                            booleanParameter(
                                    dev.stowling.v2.model.MaterialRequirements.SINGLE_MATERIAL_BOXES,
                                    "纯净盒交付", false),
                            booleanParameter(
                                    dev.stowling.v2.model.MaterialRequirements.ICE_INSTEAD_OF_WATER,
                                    "用普通冰代替水桶", false),
                            booleanParameter(
                                    dev.stowling.v2.model.MaterialRequirements.SKIP_WATER_BUCKETS,
                                    "不收集水桶", false),
                            booleanParameter(dev.stowling.v2.model.MaterialRequirements.SKIP_LAVA,
                                    "不收集岩浆桶", false),
                            new ModuleParameter(
                                    dev.stowling.v2.model.MaterialRequirements.COLLECT_SHULKER_BOXES,
                                    "收集潜影盒", "boolean", false,
                                    List.of(), null, null, null, "true"),
                            new ModuleParameter(
                                    dev.stowling.v2.model.MaterialRequirements.COLLECT_MINECARTS,
                                    "收集矿车", "boolean", false,
                                    List.of(), null, null, null, "true")
                    )
            ),
            action(
                    ConfigValidator.WITHDRAW_FOOD,
                    "取出食物",
                    "从食物箱取出指定食物，可将补给加入背包的自用保留数量。",
                    List.of(
                            reference(
                                    ConfigValidator.TARGET_REF,
                                    "食物箱",
                                    "coordinate-reference",
                                    true
                            ),
                            text(ConfigValidator.FOOD_ITEM_ID, "食物 ID", true),
                            integer(ConfigValidator.REFILL_COUNT, "拿取数量", false, 1,
                                    dev.stowling.v2.model.AutoEatOptions.MAX_REFILL_COUNT, null),
                            booleanParameter(ConfigValidator.RESERVE_FOOD, "补给并保留自用", false)
                    )
            ),
            action(
                    ConfigValidator.EAT_FOOD,
                    "进食",
                    "食用物品栏中的指定食物。",
                    List.of(
                            text(ConfigValidator.FOOD_ITEM_ID, "食物 ID", true),
                            select(ConfigValidator.ITEM_SOURCE, "物品来源", false,
                                    List.of("protected", "managed"))
                    )
            ),
            action(
                    ConfigValidator.SCAN_CATEGORY_MARKERS,
                    "扫描分类标记",
                    "扫描分类区中的标记容器并产生标记输出。",
                    List.of(
                            reference(
                                    ConfigValidator.CATEGORY_ZONE_REF,
                                    "分类区",
                                    "category-zone-reference",
                                    true
                            ),
                            integer(
                                    ConfigValidator.MAX_VOLUME,
                                    "最大扫描体积",
                                    false,
                                    1,
                                    1_048_576,
                                    null
                            )
                    )
            ),
            action(
                    ConfigValidator.SELECT_MARKER_CONTAINER,
                    "选择标记容器",
                    "从标记输出中选择一个容器。",
                    List.of()
            ),
            action(
                    ConfigValidator.READ_CONTAINER,
                    "读取容器",
                    "读取当前容器引用的内容。",
                    List.of(reference(
                            ConfigValidator.TARGET_REF,
                            "目标容器",
                            "container-reference",
                            true
                    ))
            ),
            action(
                    ConfigValidator.SAVE_CATEGORY_MARKER_CACHE,
                    "保存分类标记缓存",
                    "保存本次读取的分类标记内容。",
                    List.of(reference(
                            ConfigValidator.CATEGORY_ZONE_REF,
                            "分类区",
                            "category-zone-reference",
                            true
                    ))
            ),
            action(
                    ConfigValidator.ASSERT_NO_MANAGED_ITEMS,
                    "确认物品已处理",
                    "确认指定来源的物品已全部处理，默认检查受管物品。",
                    List.of(select(
                            ConfigValidator.ITEM_SOURCE,
                            "校验来源",
                            false,
                            List.of("collected", "carried", "managed"),
                            "managed"
                    ))
            ),
            action(
                    ConfigValidator.ASSERT_PLAYER_INVENTORY_RESTORED,
                    "确认背包已恢复",
                    "确认真实背包与全局保留物品及各任务账本一致。",
                    List.of()
            ),
            action(
                    ConfigValidator.SYNC_PLAYER_INVENTORY,
                    "同步全局背包",
                    "核对全局背包，将未归属物品交给当前任务处理；保留其他任务的物品。",
                    List.of(text(ConfigValidator.ITEM_FILTER, "物品过滤", false))
            ),
            action(
                    ConfigValidator.SYNC_COLLECTED_INVENTORY,
                    "同步延迟拾取物品",
                    "检查任务期间延迟进入背包的物品，并加入缓存存入队列。",
                    List.of(text(
                            ConfigValidator.ITEM_FILTER,
                            "物品过滤",
                            false
                    ))
            )
    );

    private TaskModuleCatalog() {
    }

    public static List<ModuleDefinition> modules() {
        return MODULES;
    }

    private static ModuleDefinition listener(
            String id,
            String name,
            String description,
            List<ModuleParameter> parameters
    ) {
        return new ModuleDefinition(
                id,
                name,
                description,
                TaskModuleKind.LISTENER,
                TaskModuleLevel.BASIC,
                parameters,
                false,
                List.of()
        );
    }

    private static ModuleDefinition action(
            String id,
            String name,
            String description,
            List<ModuleParameter> parameters
    ) {
        return new ModuleDefinition(
                id,
                name,
                description,
                TaskModuleKind.ACTION,
                TaskModuleLevel.BASIC,
                parameters,
                false,
                List.of()
        );
    }

    private static ModuleParameter triggerTarget() {
        return reference(
                "targetTaskId",
                "目标任务",
                "task-reference",
                true
        );
    }

    private static ModuleParameter triggerPriority() {
        return select(
                ConfigValidator.PRIORITY,
                "创建优先级",
                true,
                List.of("BACKGROUND", "NORMAL", "URGENT")
        );
    }

    private static ModuleParameter triggerInterval() {
        return integer(
                "intervalTicks",
                "检测间隔",
                true,
                1,
                1_200,
                "20"
        );
    }

    private static ModuleParameter triggerCooldown() {
        return integer(
                "cooldownTicks",
                "冷却时间",
                true,
                0,
                86_400,
                "100"
        );
    }

    private static ModuleParameter reference(
            String key,
            String label,
            String kind,
            boolean required
    ) {
        return new ModuleParameter(key, label, kind, required);
    }

    private static ModuleParameter text(
            String key,
            String label,
            boolean required
    ) {
        return new ModuleParameter(key, label, "text", required);
    }

    private static ModuleParameter integer(
            String key,
            String label,
            boolean required,
            int minimum,
            int maximum,
            String defaultValue
    ) {
        return new ModuleParameter(
                key,
                label,
                "integer",
                required,
                List.of(),
                minimum,
                maximum,
                1,
                defaultValue
        );
    }

    private static ModuleParameter select(
            String key,
            String label,
            boolean required,
            List<String> options
    ) {
        return new ModuleParameter(key, label, "select", required, options);
    }

    private static ModuleParameter select(
            String key,
            String label,
            boolean required,
            List<String> options,
            String defaultValue
    ) {
        return new ModuleParameter(
                key,
                label,
                "select",
                required,
                options,
                null,
                null,
                null,
                defaultValue
        );
    }

    private static ModuleParameter refreshSwitch(String key, String label, boolean enabled) {
        return new ModuleParameter(key, label, "boolean", false, List.of(), null, null,
                null, Boolean.toString(enabled));
    }

    private static ModuleParameter booleanParameter(
            String key,
            String label,
            boolean required
    ) {
        return new ModuleParameter(key, label, "boolean", required);
    }
}
