# 容器交互按任务类型决定开箱手持

- 状态：已修复
- 模块：容器交互
- 类型：模块读取任务配置或按任务分支（已核对提交 `dcf6c6e`）
- 发现于：文档审阅，[容器交互](../modules/implementation-notes/container-interactions.md)“现有存取与停止规则”

## 现象
原实现中存在“按需安全手（空手/镐）并保留”与“临时安全手并恢复 / 跨访问借手归还”两套分叉，且由 `TaskRunManager`、`MinecraftStorageAccess`、`MinecraftEmptyBoxExchange` 按 `workspace.classificationTask()` 决定；同时为绕过“无安全手”叠加了拾取满包直开特判与拾取重选安全手实验 `pickupCacheOpenHandReselectEnabled`。另文档曾遗留未落地的 `containerOpenHandRiskEnabled` 设想。

## 违反的契约或缺失的能力
根规范：公共模块禁止按任务类型分支；且容器开箱无需强绑“空手或镐”安全手策略。

## 审核结论与修复方案（2026-12-06）
用户批准**彻底移除安全手机制，全任务统一“核对方块 + 非潜行直开”**并已完成落地：

1. **统一开箱规则**：全项目所有任务开箱（含换箱、重开对账）统一经 `MinecraftContainerVisit.openAt(...)` 执行，不再找空手或镐子、不再切快捷栏或从背包换物品；到达后核对实际交互坐标方块 ID（不符立即返回 `FAILED`），潜行时原地等待解除潜行、不发右键，非潜行时直接以当前主手发送交互；临时潜影盒按实际放置颜色校验，通用 `container` 请求首次到达绑定实际方块 ID。挖盒选镐、放盒选盒、进食选食物仍由各自业务动作执行。
2. **彻底清理安全手遗产**：
   - 删除 `ContainerOpenHandPlan`、`MinecraftContainerOpenHand` 及其旧测试，移除各端口 `withOnDemandHand()` 与按 `classificationTask()` 分叉手持的逻辑；
   - 删除拾取“满包无安全手直开”特判逻辑、步骤 ID 与端口参数；
   - 彻底退役并移除拾取实验 `pickupCacheOpenHandReselectEnabled`（后端运行时分支、API 字段、Web 控制台开关与徽标、测试与文档；旧配置读取时自动清理并在下次保存省略，HTTP 创建/更新传入返回 `400 unknown JSON field`）；
   - 已删除文档中未落地的 `containerOpenHandRiskEnabled` 废弃设计说明。

## 验证结果
- 定向 Java 测试 **90 例全部通过**（含新增 `MinecraftContainerVisitTest`、迁移与 API 拒绝校验及各入口回归），定向 UI pytest **18 例全部通过**，`.\gradlew.bat assemble --offline` 打包成功（`0.1.0-alpha.426`）。
- 待游戏验证：真实服务器满包手持方块/水桶时按住潜行、松开潜行及等待期间目标方块被替换的交互时序。

## 影响范围
独立分类、拾取、普通存取、只读/缓存刷新、空盒供应/归还/交换、自动取食及中断收尾的开箱准备；以及 Web 控制台独立拾取任务卡片中“缓存开箱前重选安全手”实验入口的移除。
