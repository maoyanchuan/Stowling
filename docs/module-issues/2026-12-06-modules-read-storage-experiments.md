# 公共模块直接读取任务配置 `cleanupPolicy.storageExperiments`

- 状态：待审核
- 模块：仓库管理、中断收尾、容器交互
- 类型：模块读取任务配置或按任务分支
- 发现于：提交 `ad9f456`（alpha.424，2026-12-06 02:42）引入的 5 项仓储实验

## 现象
- 开关挂在任务的 `cleanupPolicy.storageExperiments` 下（`TaskStorageExperiments`），但多数并不属于收尾策略。
- `WarehouseLocations.partialBoxPoint`、`UnstackableZoneRemaindersModule`、`WithdrawFoodModule`、`TaskRunManager` 通过 `context.workspace().cleanupPolicy().storageExperiments()` 直接读取开关，而不是由任务把开关映射为请求约束后传入。
- 前端 `storage-experiments.js` 按任务类型决定显示哪些开关。

## 违反的契约或缺失的能力
根规范：公共模块禁止读取具体任务配置或按任务类型分支；实验只能体现为“任务开关 → 请求约束 → 模块执行”。

## 建议方案
随前 5 张上报单的审核结论一并处理：被认定为契约缺陷的项直接删除开关；保留为实验的项改为在对应模块请求中登记约束，由任务组装请求时传入，并迁出 `cleanupPolicy`。全部处理后删除 `TaskStorageExperiments` 及 `storage-experiments.js` 中失效项。

## 影响范围
同前 5 张上报单；任务配置读写（`ConfigStore`）与任务卡片实验性设置。
