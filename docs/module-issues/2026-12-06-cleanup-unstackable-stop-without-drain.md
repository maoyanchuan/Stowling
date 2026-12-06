# 不可堆叠余物处理在停止时不等待在途回执

- 状态：待审核
- 模块：中断收尾（经仓库管理 → 容器交互）
- 类型：结果与契约不符（现以任务实验开关 `drainUnstackableOnStop` 包装）
- 发现于：独立分类，不可堆叠区余物处理阶段，提交 `ad9f456`（alpha.424，2026-12-06 02:42）

## 现象
`UnstackableZoneRemaindersModule.requestStop` 默认直接 `delegate.cancel()`，`safeToStop` 默认返回 true，不等待正在进行的仓储请求结算已发批次就进入收尾。开关开启时才改为 `delegate.requestStop()` 并等待 `delegate.safeToStop()`。

## 违反的契约或缺失的能力
- [中断收尾](../modules/task-cleanup.md) 第 2 节阶段 2“在途结算”：等待已发批次完成服务端回执并入账。
- [容器交互](../modules/container-interactions.md)：有在途操作时先等待存取流程确认完成，再停止或交给统一收尾。
- 根规范将“停止未等待在途回执”列为契约缺陷示例，不得做成实验开关。

## 建议方案
停止时一律通知实际仓储请求并等待在途回执结算，删除 `drainUnstackableOnStop` 字段、UI 入口与取消分支；旧配置读取时移除。补停止结算定向测试。

## 影响范围
独立分类不可堆叠区余物；`TaskInterruptionLifecycleTest`。停止响应会变慢（等待当前箱回执）。
