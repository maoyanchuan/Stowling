# 掉落物拾取满包存缓存与返缓存

**已并入全项目主流程。** 2026-12-06，用户确认彻底移除开箱“安全手（空手或镐）”机制，全项目所有任务统一采用“核对目标方块 + 潜行等待 + 当前主手直开”规则（不再区分拾取满包直开特判，亦彻底退役并清理拾取实验 `pickupCacheOpenHandReselectEnabled`）。

## 拾取与存入顺序

1. 独立拾取任务（`PICKUP`）或组合任务（`COMBINED`）的拾取阶段观察收集范围并同步真实背包。背包已满或本轮掉落物已收完时，向[仓库管理](../modules/warehouse-management.md)提交缓存范围和允许存入的物品。仓库管理按既有交互距离与顺序选箱，把单箱请求交给[容器交互](../modules/container-interactions.md)。
2. 已有可复用菜单时继续存入；需要开箱时，由容器交互请求移动模块到达交互站位。到达后容器交互不切槽、不找空手或镐子、不交换背包物品，直接核对当前交互坐标的实际方块 ID：
   - 与预期容器方块 ID 不符时立即返回带坐标、预期 ID 与实际 ID 的 `FAILED`，不发送开箱交互；
   - 目标一致但玩家仍在潜行（`player.isSecondaryUseActive()`）时原地等待，期间不发送交互，后续 tick 重新核对方块与潜行状态；
   - 目标一致且非潜行时，直接保持当前主手并发送开箱交互。
3. 容器交互按对应菜单与批次的服务端回执确认存入数量。需要重同步时，按同一目标方块 ID 与直开规则重开原容器核账。仓库管理汇总成交量，按请求处理范围内换箱；有未确认量时结束本次存入并单列明细。拾取按仓储结果决定继续拾取、存放或收尾。掉落物已收完且本轮未锁定货物已确认存妥时完成。

## 执行范围

独立拾取（`PickupCacheCycle`）、展开式拾取（含组合任务拾取阶段）、返缓存、分类、缓存打包、容量读取、自动取食与全局收尾等所有容器访问，均统一由[容器交互](../modules/container-interactions.md)按上述“核对方块 + 非潜行主手直开”规则执行，不再在任务管理器或端口层记录拾取专属的满包直开步骤权限。

## 失败与中断收尾

目标方块被替换、潜行等待超时或无法到达时取消本次导航并将原因随 `FAILED` 返回，期间不发送开箱交互。缓存全满或不可用、菜单失效和确认超时继续按各自流程处理。

停止时仓库管理停止派发新的单箱请求，容器交互结算已发批次。仓库管理交回成交、已确认未存和未确认明细及原因，供[中断收尾](../modules/task-cleanup.md)处理。独立拾取在缓存已满或存入失败而需保留货物时停止继续拾取。

## 配置迁移

- 实验标识 `pickup-full-inventory-open-fallback` 与 `pickup-cache-open-hand-reselect` 均已彻底退役。
- 新建和更新任务时，接口将旧字段 `pickupFullInventoryOpenFallbackEnabled` 与 `pickupCacheOpenHandReselectEnabled` 均视为未知字段并返回 `400`；创建、更新与列表响应均省略这两个键；Web 控制台已移除对应实验开关与徽标。新步骤也不再接受参数 `pickupFullInventoryOpenFallback`。
- 读取旧配置时自动忽略并清除 `pickupFullInventoryOpenFallbackEnabled`、`pickupCacheOpenHandReselectEnabled` 的旧值（真、假、空值或缺省），以及每个任务顶层步骤及嵌套 `steps`、`otherwise` 中的旧步骤参数 `pickupFullInventoryOpenFallback`；读取保留磁盘原文件字节，下次正常保存时省略上述旧键。
