# 移动模块实现说明

本页记录移动模块当前的接入实现，供修改模块时核对。模块职责、请求约束与结果契约以[移动模块开发流程](../navigation-and-standing.md)为准；修改本页描述的实现须先按[模块问题上报](../../module-issues/README.md)经用户审核。

## 当前接入（alpha.425）

alpha.425 已接入两种移动请求。普通坐标、水平区块和移动实体由 `CoordinateMovement` 推进。容器访问和挖盒通过 `ContainerApproach` 提交入口及站位约束。作业预选的回收站位额外提供需要够到的盒子，保留低支撑面落稳和避让要求。客户端通过 `ClientThreadNavigationPort` 调用同一 `BaritoneAutomationNavigation`，调度器继续通过该端口确认停止。逐项验收和待游戏验证内容见[迁移执行单（归档）](../../archive/task-movement-migration.md)。
