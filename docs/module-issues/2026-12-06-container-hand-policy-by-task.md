# 容器交互按任务类型决定开箱手持

- 状态：待审核
- 模块：容器交互
- 类型：模块读取任务配置或按任务分支（已核对提交 `dcf6c6e`）
- 发现于：文档审阅，[容器交互](../modules/implementation-notes/container-interactions.md)“现有存取与停止规则”

## 现象
模块实现说明记载：“独立分类每次重开箱时复核实际主手，存取结束或安全停止后保留选槽和已完成的交换。其他任务在批次内复用安全手持槽位，存取结束或安全停止后恢复。”另有拾取实例开关 `pickupCacheOpenHandReselectEnabled` 与分类实验 `containerOpenHandRiskEnabled` 也改变开箱手持。说明手持策略按任务类型在模块内区分，而不是由请求约束传入。

代码中可区分三条路径：

- `TaskRunManager` 构造执行上下文时，根据 `workspace.classificationTask()` 为存、取、读选择 `withOnDemandHand()` 端口，选择发生在装配时。
- `MinecraftStorageAccess.newVisit` 和 `MinecraftEmptyBoxExchange.newVisit` 在访问实现中直接读取同一任务标志，选择是否使用按需手持。
- 自动取食经 `MinecraftContainerVisit.food` 使用当前主手；`openWhenPrepared` 在该路径直接交互并设置 5 秒期限。“其他任务复用安全手持”不能概括取食。见[取食约束上报单](2026-12-06-container-food-withdrawal-contract.md)。

## 违反的契约或缺失的能力
根规范：公共模块禁止按任务类型分支；任务差异只能通过已登记的请求约束传入。模块文档中尚未登记“手持策略”约束。

## 建议方案
在容器交互请求中登记“手持策略”约束，覆盖当前主手、按需选手并保留、临时安全手持并恢复，以及已启用的拾取重选与主手风险判断。由各调用方按主流程与实验开关传入，移除模块内按任务身份选策略的逻辑。

## 影响范围
独立分类、拾取、普通存取、自动取食的开箱准备；需保持各任务已确认主流程不变。
