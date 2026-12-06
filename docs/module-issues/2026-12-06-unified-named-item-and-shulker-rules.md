# 全项目统一命名物与潜影盒处理规则

- 状态：已修复
- 模块：仓库管理、容器交互、物品身份与各任务共享策略
- 类型：模块读取任务配置或按任务分支 + 结果与契约不符
- 发现于：排查 02 号（批取匹配分叉）与 05 号（改名空潜影盒判定分叉），提交 `aba3416`

## 现象

历史演进中，独立分类任务（`classificationTask() == true`）单独合并了“仅保护改名的可堆叠散货”，并通过在物品会话键中引入 `~` 备选类别后缀来同时兼容独立分类新规则和组合/旧流程的旧规则（`@stowling:named_item`）。导致以下分裂与缺陷：

1. **批取匹配按任务分叉**：`WarehouseAccess.startBatch` 读取 `workspace().classificationTask()` 传给 `MinecraftContainerWithdrawalPort.startClassificationBatch` / `ClassificationBatchPolicy`，决定命中 `~` 还是 `@`。
2. **改名空潜影盒判定按任务分叉**：空盒供应、空盒归仓确认（`StorageTransferBatchConfirmation`）、来源留存与残批估算按 `classificationTask()` 决定改名空盒是否算空盒；且拾取满包换盒与机器人仓库续装不查盒名，行为自相矛盾。
3. **Chest Tracker 历史库存与实时分类口径打架**：`ChestTrackerInventorySource` 记录盒类别时不带任务模式，把改名装货盒记为 `stowling:named_item`，与独立分类实时读取的盒内类别冲突。
4. **独立分类补料分支存在误抓隐患**：`MinecraftStorageAutomation.CacheBoxBatch.packingRequest` 在空数量表分支按基础 ID 重选盒内物，混装盒含普通石头与改名石头时可能误抓改名石头。
5. **材料收集未保护改名可堆叠散货**：材料收集按基础 ID 匹配时，会把改名石头、改名空桶等改名可堆叠散货当普通材料取走交付。

## 违反的契约或缺失的能力

- 根规范：公共模块禁止读取具体任务配置或按任务类型分支。
- 命名物与潜影盒的业务语义在独立分类、组合分类、历史库存、空盒系统与材料收集间严重分裂。

## 用户批准的统一方案（2026-12-06）

全项目统一采用以下**唯一一套**命名物与潜影盒处理规则，彻底移除 `~` 双路由编码及所有因命名物/改名空盒产生的 `classificationTask()` 分叉：

1. **潜影盒（空盒、装货盒、混杂盒）**：
   - 统一按潜影盒处理（不是不可堆叠杂物），业务路由、空盒判定、拆装与历史库存统计一律**忽略盒壳的自定义名称等额外组件**：
     - **空潜影盒**（不论是否改名）：全项目统一视作普通空盒，参与空盒供应、打包、满包换盒、来源留存、空盒归仓，以及材料收集的空盒装箱与同色空盒清单需求；
     - **装货潜影盒 / 混杂盒**（不论是否改名）：一律只看盒内物品决定分类、拆盒、续装或取料。
   - 底层点击确认、槽位回执、账本扣账与原盒回收校验仍保留准确实物组件身份（如会话键与持久锁键），不丢账。
2. **不可堆叠散件（非潜影盒，堆叠上限 = 1）**：
   - 忽略自定义名称，全项目统一按原物品类型或不可堆叠区规则处理（独立分类、组合分类、材料收集一致）。
3. **改名可堆叠散货（非潜影盒，堆叠上限 > 1，如改名石头、改名空桶）**：
   - 全项目统一受保护，类别为 `stowling:named_item`：
     - 所有分类任务（独立分类、组合分类、内联分类）：不进普通物品分类位，走不可分类分流；修复 `packingRequest` 在空数量表补料时按基础 ID 可能误抓混装盒内改名可堆叠散货的缺口；
     - 材料收集：同样跳过改名可堆叠散货（不取用、不抵扣需求，拆装货盒时跳过盒内改名可堆叠散货；不可堆叠物与潜影盒不受影响）；
     - 拾取与缓存压缩：照常捡起并随缓存压缩装进混杂盒（不丢名字，后续分类拆盒时仍受保护进入不可分类）。
4. **清理双路由遗产**：
   - 移除物品会话键中的 `~` 备选类别段及相关双模式解析分支；
   - 移除 `WarehouseAccess.startBatch`、`ContainerWithdrawalPort`、`MinecraftContainerWithdrawalPort`、`ClassificationBatchPolicy`、`ItemIdentity`、`StorageTransferBatchConfirmation` 等处因命名物或改名空盒而传递/读取的 `classificationTask` 参数与分支；
   - `ChestTrackerInventorySource` 与实时库存统一采用同一套盒子/物品分类判定。

> 注：02 号问题中的“批取上限改名”与“取出预留 2 格参数化”按用户指示延后至后续迭代处理，保留在 `docs/tmp-issues/02-batch-matching-and-reserve-slots.md`。

## 影响范围

- `ItemIdentity`、`MinecraftItemIdentity`、`ClassificationBatchPolicy`、`WarehouseAccess`、`ContainerWithdrawalPort`、`MinecraftContainerWithdrawalPort`、`StorageTransferBatchConfirmation`、`ChestTrackerInventorySource`、`TaskRunWorkspace`、`ResolveContainerCategoriesModule`、`MinecraftStorageAutomation`（分类、组合、溢出、空盒供应/结算、材料收集）、`RobotWarehousePackingPlan`、`MinecraftWarehouseManagement` 及相关定向 Java 测试。
- 业务行为变化（已获用户批准）：组合/内联分类、空盒供应/归仓与历史库存统一到与独立分类一致的命名物与潜影盒规则；材料收集新增保护，跳过改名可堆叠散货（不可堆叠物与潜影盒不受影响，改名空盒在材料收集也可作普通空盒使用）。

## 验证结果

- 17 个定向 Java 测试类共 **188 项全部通过**（0 失败、0 错误、0 跳过），覆盖 `~` 键移除、四类命名物统一路由、空盒回执确认、Chest Tracker 历史盒类别一致、补料不误抓混装盒改名石头、机器人仓库纯盒区分，以及材料收集跳过改名可堆叠散货且放行改名不可堆叠物与潜影盒。
- 离线构建 `.\gradlew.bat assemble --offline` 成功，产出 `0.1.0-alpha.427` 主安装包与源码包，旧版 `alpha.426` JAR 已清理。
- 待游戏验证：真实服务器回执下混装盒只取普通石头后的原盒回收，以及改名空盒从供应、装箱到归仓的完整流程。
