# 机器人仓库有未确认数量时仍转交总溢出

- 状态：待审核
- 模块：仓库管理
- 类型：结果与契约不符（现以任务实验开关 `confirmedOverflowHandoff` 包装）
- 发现于：独立分类、组合分类，机器人仓库 → 总溢出交接阶段，提交 `ad9f456`（alpha.424，2026-12-06 02:42）

## 现象
`RobotWarehouseOverflowHandoff.accept` 在机器人仓库请求失败、模块可安全停止且资源已回收时，直接取消仓库请求并把失败改写为成功，转入总溢出。默认（开关关闭）不检查 `result.unconfirmed()`，仍有未确认数量时也会交接。
开关开启时才要求 `result.unconfirmed().isEmpty()`，否则原样上报失败。

## 违反的契约或缺失的能力
- [仓库管理](../modules/warehouse-management.md) 第 2 节“中断与结束”：有数量仍未确认时，结束本次办理并明确列出，禁止将其转投下一箱。
- 第 3 节：请求量 = 已确认成交 + 已确认未成交 + 未确认量，未确认部分不能全部重发。
- 根规范：契约缺陷不得包装成任务级实验开关。

## 建议方案
把“有未确认数量时不交接、原样上报失败及明细”定为仓库管理固定行为，删除 `confirmedOverflowHandoff` 字段、UI 入口与旧分支；旧配置读取时移除该字段。补仓库交接定向测试。

## 影响范围
独立分类、组合分类的溢出交接；`TaskStorageExperiments`、`storage-experiments.js`、`RobotWarehouseOverflowHandoffTest`、`ClassificationUnifiedOverflowRoutingTest`。行为上，原先“静默继续总溢出”的情形会变为失败并进入收尾。
