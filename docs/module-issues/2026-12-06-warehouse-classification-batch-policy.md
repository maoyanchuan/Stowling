# 批量取出按任务身份选择物品匹配规则

- 状态：部分已修复（匹配分叉已随[全项目统一命名物与潜影盒处理规则](2026-12-06-unified-named-item-and-shulker-rules.md)在 `0.1.0-alpha.427` 中修复；批取上限改名延后，见 [02 号临时清单](../tmp-issues/02-batch-matching-and-reserve-slots.md)）
- 模块：仓库管理、容器交互
- 类型：模块读取任务配置或按任务分支
- 发现于：分类批量取出，提交 `dcf6c6e`，静态核对

## 现象

`ContainerBatchWithdrawal.start` 向 `WarehouseAccess.startBatch` 显式传入 `stackLimit`。容器侧 `ClassificationBatchPolicy.hasCapacity` 以已占用的堆叠数与该值比较，每选入一组占一个名额。

同一次调用中，`WarehouseAccess.startBatch` 另行读取 `workspace().classificationTask()` 并传给 `MinecraftContainerWithdrawalPort.startClassificationBatch`。该标志最终进入 `ItemIdentity.classificationCategory`；对于带备选分类的物品键，它决定匹配哪一个类别，从而影响可取物品和排序。

## 违反的契约或缺失的能力

[容器交互第 5 节](../modules/container-interactions.md)登记的“分类数量上限”对应批次容量；[仓库管理](../modules/warehouse-management.md)及容器交互要求按请求表达调用方差异。数量参数已经随请求传递，但物品匹配语义仍由仓库从任务身份推断。

## 建议方案

审核通过后将容量明确登记为“单批最多取出堆叠数”，说明计量单位；沿请求明确所需的物品匹配规则，取代仓库读取任务身份的分支。需分别保留独立分类及其他批取调用方现有的物品匹配结果和容量。

## 影响范围

分类批取的来源筛选、优先顺序与批次容量。拟用定向测试分别核对相同上限下带备选类别的物品匹配、相同匹配策略下不同上限的取出组数。食物补给的请求量按物品个数计算，走单独的取出路径。
