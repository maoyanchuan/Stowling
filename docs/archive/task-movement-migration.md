# 全任务移动模块迁移执行单

> **已归档（历史迁移执行单）**：全任务移动模块迁移已于 `alpha.425` 完成自动化验收，仅作历史记录，不作为现行开发规范或待执行指令；现行规范见 [项目开发规范](../../AGENTS.md) 与 [移动模块开发流程](../modules/navigation-and-standing.md)。

**交付目标**是让所有任务的玩家移动都经同一公共移动模块执行。任务或动作模块选业务目标、提交坐标和类型、更新或停止请求、消费结果。启动寻路、选择可达站位、避让、移动重试、到达判定和停止确认统一在公共模块实现和修复。执行时先同步当前分支，保留工作区已有修改。盘点基于 `52cc829`，以下类名用于定位当前入口。[项目规范](../../AGENTS.md) · [移动模块](../modules/navigation-and-standing.md) · [容器交互](../modules/container-interactions.md) · [仓库管理](../modules/warehouse-management.md)

## 逐项迁移

| 任务或共用路径 | 从哪里接入 | 这条路径怎样验收 |
| --- | --- | --- |
| 普通移动到坐标、自定义任务中的移动步骤 | `MoveToCoordinateModule`。手动坐标和保存坐标提交“到坐标”；引用步骤输出或带交互标志的已存步骤按原语义处理。 | 核对目标格、保存坐标维度和不可达结果。显式移动步骤可独立完成，旧任务仍能运行。 |
| 掉落物拾取、拾取后存缓存、组合任务的拾取阶段 | 坐标和区域拾取共用 `DroppedItemCollectionEngine`。经公共模块追踪实体当前格；核对 `PickupCacheCycle` 返缓存时的取消，以及 `WarehousePickupDeposit` 的选箱顺序。 | 实体换格后走向新目标；拾取观察范围与移动到达半径保持各自含义。到达后仍等拾取回执，返缓存后按原条件继续。 |
| 独立分类、组合任务的分类阶段、不可堆叠分类 | 从 `MoveToCoordinateModule` 移出纯盒先补盒、来源受阻和同组换箱决定。分类负责阶段选择，仓库管理负责范围内换箱；实际开箱由 `MinecraftContainerVisit` 按需请求“到交互位置”。检查标记箱、来源箱、储存箱、机器人仓库和溢出交付。 | 绑定站位仍须满足接地、落稳等原有约束；双箱可尝试同一箱的另一入口。受阻不计满箱；组合任务复用对应阶段。 |
| 手动刷新缓存、分类内部刷新标记 | `MinecraftContainerCacheRefresh` 去未加载区块时提交只看 X/Z 的“到坐标”。盘点或读标记时沿容器访问入口移动。 | 区块途中加载即可停走并扫描；保留手动刷新允许原地读箱的条件，以及分类内部标记刷新的独立规则。 |
| 自动进食与食物箱补给 | 成对处理 `TaskFlowTemplates.autoEat/scheduledEating` 的前置移动和 `MinecraftContainerFoodAccess` 的原地取食入口。需开食物箱时，由容器模块请求接近。 | 优先身上食物时可在原地进食；配置为先补给时仍先到食物箱。检查补给途中的停止和回执。 |
| 自动收集材料、分类打包、临时潜影盒回收 | 材料盘点、取料和交付复用单箱访问。集中迁移 `MinecraftStorageAutomation` 调用的 `PackingStandSearch`、`MinecraftShulkerAction`。已选玩家脚下格用“到坐标”；需要够到盒子用“到交互位置”；追掉落盒用原有半径的“到坐标”。 | 放盒、挖盒、确认回收入包仍由作业负责。核对正常完成及中断后回收，保留已有选址、空间限制和物品归属。 |
| 自定义读、取、存、查找标记及生成的任务步骤 | `TaskInteractionCompiler`、`TaskFlowTemplates`、`TaskFlowNormalizer` 和 Web 的 `v2-task-model.js` 都要核对。检查前置移动与后续开箱是否为同一次访问，区分用户显式编排的独立移动。 | 从新建任务和已保存任务各走一遍代表路径。菜单可复用时直接复用；需要开箱时由容器模块发起移动。 |
| 调度暂停、抢占、中断存放与恢复 | `TaskFlowExecutor.safePauseNode` 目前识别显式移动步骤；`TaskRunManager` 会请求和轮询导航停止。迁移生成步骤时一并核对暂停边界、中断流程及所委托的开箱和回收。 | 能区分正在停止、已停妥和无法确认安全停止。保留移动前暂停、恢复后重新发起的时机；在途容器批次先按原流程结算。 |

## 实施与完成条件

1. **先统一公共入口，再逐行迁移。** 复用 `NavigationPort`、`BaritoneAutomationNavigation`、`ContainerApproach` 及客户端线程适配。用普通坐标和分类受阻先跑通两种请求，然后继续完成表中其余路径。同一能力只实现一次，场景差异由请求约束表达。
2. **保持已确认的行为。** 迁移前对照对应任务流程，保留既有站位、避让、等待重试、菜单复用和中断结果。确需调整执行行为时，按根规范记录差异并接入受影响任务实例默认关闭的实验开关。改动 Web 生成器前遵循 UI 阅读路由。[分类流程](../task-flows/classification.md) · [刷新缓存](../task-flows/refresh-cache.md) · [自动进食](../task-flows/auto-eat.md) · [中断收尾](../modules/task-cleanup.md)
3. **沿实际调用复核覆盖。** 搜索 `MOVE_TO_COORDINATE` 的生成和消费，以及 `NavigationPort`、`context.navigation()`、`startInteraction`、`startHorizontal`、`startWithinRadius`、`ContainerApproach` 和直接驱动 Baritone 的调用。逐个核对普通、实验、恢复分支。任务侧仅保留请求和业务结果处理；线程调度、追踪和底层寻路属于公共实现。每一行都应能指出实际调用公共模块的位置。
4. **按路径验证和交付。** 公共入口可从 `BasicModuleSemanticsTest`、`ContainerApproachTest` 入手。拾取、刷新、打包和暂停可分别定位 `DroppedItemCollectionEngineTest`、`MinecraftContainerCacheRefreshTest`、`PackingStandSearchTest`、`ClassificationFoodPauseTest`。按实际改动选择最小定向用例，补足表中涉及的回归路径。最后运行 `.\gradlew.bat assemble`，按根规范交付，并说明各路径的验证结果、实验开关和待用户游戏验证项。


## alpha.425 逐项验收

下表记录自动化验收及运行时代码入口。游戏验证待用户执行。本次统一移动实现，没有新增实验字段。分类站位、打包站位实验、刷新原地读取、进食优先级及收尾的业务条件沿用各任务配置。

| 路径 | 运行时入口 | 已核对的结果 |
| --- | --- | --- |
| 普通及自定义移动 | `MoveToCoordinateModule → MovementRequest` | 手动与保存坐标精确到格，保存点核对维度。交互标志与步骤输出使用容器入口。显式步骤独立完成或报告不可达。 |
| 拾取与返缓存 | `DroppedItemCollectionEngine → CoordinateMovement`，`PickupCacheCycle → WarehousePickupDeposit` | 实体换格重定向，拾取回执独立确认，达到重试上限报告失败。返缓存取消追踪，按可达性和原顺序选箱，保留部分成交和满箱条件。 |
| 分类、组合及不可堆叠分类 | `WithdrawItemsModule / DepositItemsActionModule → 仓储访问 → MinecraftContainerVisit` | 实际读写时请求接近，纯盒补给先于投递。来源受阻由取料阶段处理，储存受阻保留余量并重新选箱。绑定站位、双箱入口和原有容量确认分别验收。 |
| 缓存与内部标记刷新 | `MinecraftContainerCacheRefresh → CoordinateMovement.horizontal`，读箱进入 `MinecraftContainerVisit` | 区块加载后停走并扫描。手动就近读取和分类内部标记读取继续使用各自的站位约束。 |
| 自动进食及补给 | `WithdrawFoodModule → WarehouseAccess → MinecraftContainerFoodAccess → MinecraftContainerVisit` | 身上已有自用食物时可先吃；配置先补给时首先取食。开箱前停止返回零成交，已发批次按原设置结算。 |
| 材料、打包及临时盒回收 | `MinecraftStorageAutomation → PackingStandSearch / MinecraftShulkerAction → MovementRequest / CoordinateStandRoute` | 存取走容器访问，放盒复核、低支撑面、失败换位、掉落盒安全范围和追踪间隔均有定向覆盖。正常与中断回收入包沿用同一归属确认。 |
| 自定义、旧任务及 Web 生成步骤 | `TaskInteractionCompiler / TaskFlowTemplates / v2-task-model.js`，旧配置经 `TaskFlowNormalizer` | 读、取、存和查找标记按实际访问接近。测试覆盖生成和重新读取、自动流程去除重复移动、自定义显式移动保留及已持有菜单的访问路径。 |
| 暂停、抢占、中断及恢复 | `TaskFlowExecutor.safePauseNode`，`TaskRunManager → NavigationPort.requestStop / pollStop` | 在下一次访问前暂停，已开始的批次先结算。恢复沿原运行继续。正在停止和状态未知时保留执行权，确认停妥后再交接。 |

本轮通过 266 项定向 Java 用例与 3 项定向 pytest，`gradlew.bat assemble` 独立构建安装包和源码包。实机验收重点为双箱绑定站位、实体换格与区块中途加载、取食途中停止，以及有临时盒或在途批次时的抢占与恢复。
