# 自动进食补给中断时不响应停止

- 状态：待审核
- 模块：容器交互（取食请求）
- 类型：缺少请求约束或结果类型（现以任务实验开关 `stopFoodAfterBatch` 实现，模块直接读取任务配置）
- 发现于：自动进食，食物箱补给阶段，提交 `ad9f456`（alpha.424，2026-12-06 02:42）

## 现象
`WithdrawFoodModule.requestStop` 默认为空实现，补给途中收到停止仍完成一次完整补给。开关开启时，已发出点击则调用 `visit.stopFoodAfterBatch()`：结算当前批次、归位光标、关箱并交回实取数量与背包格。

## 违反的契约或缺失的能力
- [中断收尾](../modules/task-cleanup.md) 第 4 节“自动进食”：正在开箱时可取消；已发点击由容器模块结算并交回实取数量与背包格。默认行为与此不一致。
- 开关值在任务模块内直接读 `cleanupPolicy.storageExperiments`，并调用容器访问的专用停止方法，不是经已登记的请求约束传入。

## 建议方案（需用户选择）
A. 视为契约缺陷：停止时固定按当前批次结算后关箱，删除开关。
B. 视为策略实验：在容器交互取食请求中登记“停止方式”约束，任务开关只映射为该约束；默认保持完成整次补给。

## alpha.426 接入进展

现有实例开关已映射为公共定量取出请求的 `stopAfterBatch` 约束。任务提交请求后由单箱访问处理停止与结算。是否统一改变关闭开关时的停止行为，仍待单独审核。

## 影响范围
自动进食及抢占其他任务时的补给；`MinecraftContainerFoodAccess`、`FoodConsumptionPort`、`AutoEatTask`、`BasicModuleSemanticsTest`。
