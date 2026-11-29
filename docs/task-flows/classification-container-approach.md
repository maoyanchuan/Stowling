# 分类容器寻路内收防提前停步

流程标识：`classification-container-approach-tight-goal`。状态：**待验证**。

## 目的与范围

解决独立分类任务中前往**无指定站位**的容器目的地（如物品来源／缓存容器、未启用指定站位的分类箱、不可分类、总溢出、机器人仓库、空盒仓库等）时，角色在交互距离最外圈边缘提前停下、等待重试后再迈一步才开箱的问题。

- **开关字段**：任务配置 `tightContainerApproachEnabled`（布尔值，默认 `false`）。
- **适用范围**：仅对独立分类任务（`kind == CLASSIFICATION`）生效。拾取、旧组合分类、普通任务、材料收集、单独刷新缓存与自动进食任务保持原主流程，不受此开关影响。
- **与指定站位的关系**：已配置指定站位的分类目标容器继续使用已并入主流程的 [分类指定站位的范围判定与落稳开箱](classification-standing-range.md)（`standingRangeGoal` 与落稳校验），本开关仅作用于 `standingArea == null` 的无指定站位容器寻路，两者互不覆盖。
- **与页面调试显示的关系**：页面“调试模式”仅控制底部“实验性设置”子菜单的显示与隐藏，不修改已保存的执行值；开关开启后，即使收起菜单或隐藏调试入口，仍可在任务卡片查看生效状态与标识 `classification-container-approach-tight-goal`。

## 输入与输出

- 输入：本轮冻结的分类任务配置（含 `tightContainerApproachEnabled`）、容器目标及其入口方块、玩家当前真实位置与视线高度、实时交互距离 `blockInteractionRange` 与掉落物拾取避让范围。
- 输出：导航到达可交互位置后进入既有安全手持切换与开箱存取流程，存取确认与记账规则不变。

## 主流程与调试流程差异

### 开关关闭（主流程基线）

1. 前往无指定站位容器时，调用 `BaritoneNavigationService.interactionGoal` 按方块中心 `(x + 0.5, z + 0.5)` 以及 `y + eyeHeight` / `y + eyeHeight + 0.5` 生成候选 `GoalBlock` 集合。
2. 行走中每 tick 用玩家真实 `isWithinBlockInteractionRange(target, 0.0D)` 与拾取安全判定是否到达；若 Baritone 停在最外圈边缘导致真实距离不足，等待 20 tick 后将当前脚部方块加入 `rejectedStances` 并重试寻路。

### 开关开启（调试流程）

1. **首次寻路优先使用稳定可达内圈**：调用 `BaritoneNavigationService.strictInteractionGoal`，仅纳入**整格内任意水平点**（最远角水平距离 `|x - target.x|, |z - target.z|`）在真实平地视线高度 `y + eyeHeight` 下均满足 `< reach` 且符合拾取避让的候选方块，不再对平地无条件放宽 `+ 0.5` 高度。
2. **持续行走、进入真实范围即停步开箱**：角色向内圈连续行进期间，仍每 tick 使用玩家真实 `isWithinBlockInteractionRange(target, 0.0D)` 与拾取安全检测；一旦进入真实交互范围立即取消寻路、切换安全手持并开箱，避免在外圈边缘提前刹停。
3. **受限地形回退**：若稳定可达内圈为空（例如高处容器或狭窄通道仅边缘／楼梯可达），或首次内圈寻路不可达触发重试时，自动回退到原有 `interactionGoal` 候选集（仍遵守 `rejectedStances` 与拾取避让），不降低原有可达性。

## 完成、失败与中断

- 完成条件：玩家处于容器真实交互距离内且避开掉落物拾取区，完成安全手持准备并正常打开容器。
- 失败条件：内圈与回退候选集均不可达、重试耗尽、容器被遮挡超时未打开时，沿用既有换箱、来源归还与中断收尾规则，不把寻路受阻误判为满箱。
- 中断与进食暂停：沿用 [分类主流程](classification.md) 的安全节点暂停与 [中断收尾](../task-cleanup.md)，不新增临时资源，取消时正常停止寻路。

## 验证状态

- 当前状态：**待验证**（交付版本 `0.1.0-alpha.357`）。
- 自动回归：58 项相关 Java 测试（`BaritoneNavigationServiceTest`、`BaritoneAutomationNavigationTest`、`StandingRangeNavigationTest`、`ContainerApproachTest`、`ClientThreadNavigationPortTest`、`ClassificationVisitPolicyTest`、`ConfigStoreTest`、`V2ControlServerTest`）通过；24 项针对性 pytest 用例（模型、结构与 Node UI 交互）通过；28 项 Playwright 用例因本机缺少 Chromium 二进制被跳过。
- 待用户在实际游戏中开启调试开关验证无指定站位容器寻路与开箱表现，确认后再决定是否并入主流程或废弃清理。
