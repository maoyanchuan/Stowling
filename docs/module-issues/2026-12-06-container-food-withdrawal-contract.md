# 指定食物箱取出隐含开箱与落格策略

- 状态：待审核
- 模块：仓库管理、容器交互
- 类型：缺少请求约束
- 发现于：自动进食，从指定补给箱取食，提交 `dcf6c6e`，静态核对

## 现象

`WithdrawFoodModule.start` 向 `WarehouseAccess.startFood` 提交补给。`MinecraftFoodConsumptionPort` 转交容器模块的 `MinecraftContainerFoodAccess`。结束时 `WarehouseAccess.settleFood` 按回执结算取出量；请求锁定自用时，按回执中的实际落格调用 `reserveAcquiredFood`。

单箱取食入口隐含三项行为：

- `MinecraftContainerVisit.food` 使用当前主手；`openWhenPrepared` 以空手持策略对象识别这条路径，发出交互后设置 5 秒开箱期限。
- `findFoodSource` 按配置的基础物品 ID 和可食用组件选来源。回执保留实际取出物品的精确身份。
- `findFoodDestination` 优先在可用快捷栏或副手合堆，其次用这些位置的空格，最后用普通背包中的首个可用格。单箱回执返回取得食物的背包格。

## 违反的契约或缺失的能力

[仓库管理第 3、4、6 节](../modules/warehouse-management.md)已将补给定义为指定位置的“取出”，并要求交回实际背包格。[容器交互第 1、5 节](../modules/container-interactions.md)对操作的列举不一致，第 5 节另列“食物补给”，调用方无法通过已登记的普通取出约束表达上述来源筛选、开箱和落格行为。仓库与容器操作名不必逐项相同；待审核的是专用入口绑定的策略。

## 建议方案

两层统一按“从指定单箱取出”描述此次请求。审核通过后登记来源筛选、目标槽优先顺序及开箱策略，明确按回执返回精确数量、实际落格与未确认量。仓库透传本次请求的约束；单箱内部可保留适合精确拆分与光标归位的实现。当前主手及 5 秒期限仅用于请求该行为的访问。手持与[已有上报单](2026-12-06-container-hand-policy-by-task.md)一起审核，停止时机沿用[独立上报单](2026-12-06-container-food-stop-after-batch.md)。

## 影响范围

范围限于补给取出、仓储结算及自用锁格。拟用定向测试覆盖三档落格顺序、部分取到时的数量与槽位、未确认量，以及普通取出保持原策略。进食触发、持续进食和使用键保护沿用现行基线。
