# 掉落物拾取满包开箱兜底与开箱异常收尾

## 既定主流程基线（开关关闭时）

1. **输入与顺序**：
   - 拾取任务（`PICKUP` / `COMBINED` 拾取阶段）观察收集点范围内的掉落物并同步真实背包；
   - 当背包已满或掉落物已收完时，进入缓存存入阶段，扫描缓存位置并按交互距离与顺序选取目标容器；
   - 通过 `ContainerTransferPort` -> `MinecraftContainerTransferPort` -> `MinecraftContainerVisit` 靠近并打开容器；
   - 打开容器前由 `MinecraftContainerOpenHand` 选择一个空背包槽位或镐子（`ItemTags.PICKAXES`）作为安全手持槽位，打开后还原原手持槽位并分批确认存入；
   - 若缓存存入完成后仍有未清理的掉落物，继续下一轮拾取，直至全部掉落物消失且未锁定物品存入完成。
2. **完成、失败与中断收尾**：
   - 正常完成条件：收集点无剩余掉落物，且本轮未锁定物品已全部存入缓存；
   - 失败条件：无法到达容器、缓存全满或不可用、背包无空槽位且无镐子导致无法准备安全手持槽位、或存入超时/菜单失效；
   - 中断收尾：开箱前置失败（如缺少空槽或镐子）必须以 `FAILED` 正常结束当前在途存取并释放 `inFlight` 状态，使中断流程与停止确认正常完成，不得卡死在 `INTERRUPTING / 等待在途操作确认`。

## 独立实验：满包无安全手直开容器（待验证）

- **稳定标识**：`pickup-full-inventory-open-fallback`
- **配置字段**：`pickupFullInventoryOpenFallbackEnabled`（布尔值，默认 `false`）
- **步骤参数**：`pickupFullInventoryOpenFallback`（仅在开启时写入拾取/组合任务的拾取存缓存及对应返缓存步骤）
- **开关归属**：按任务实例粒度接入含拾取阶段任务（`PICKUP`、`COMBINED`）卡片底部的「实验性设置」子菜单；纯分类（`CLASSIFICATION`）及其他不含拾取阶段的任务不接入、不渲染控件，后端读取与保存时强制归零为 `false`。
- **与已有实验关系**：与 `errorSkipEnabled`、`failureCooldownEnabled`、`cachePolicy` 相互独立，可自由组合，不隐含覆盖。

| 状态 | 执行差异 |
| --- | --- |
| **关闭（默认主流程）** | 打开容器始终要求至少一个空背包槽位或镐子；36 格全满且无镐子时直接返回 `FAILED` 并报告原因，不再卡死。 |
| **开启（实验流程）** | 有空槽位或镐子时依然优先切换安全手持槽位；仅当 36 格全满且无空槽位、无镐子时，执行两项前置校验：<br>1. 玩家当前未潜行（`!player.isSecondaryUseActive()`；若处于潜行则等待解除，不发开箱交互）；<br>2. 客户端当前坐标方块 ID 仍与 `target.type()` 一致（若已不是预期容器则直接返回 `FAILED`，不发开箱交互）。<br>两项均通过后，跳过切手直接右键打开该容器。未开启该开关的其他任务和公共容器操作完全不受影响。 |

## 验证状态

- 当前状态：**待验证**（等待用户游戏实测确认，不可自动并入主流程）。
- 2026-12-02，`0.1.0-alpha.396`：已通过本次定向 Java 回归测试（`MinecraftContainerOpenHandTest`、`MinecraftStorageSessionTest`、`PickupCacheCycleTest`、`ConfigValidatorTest` 以及 `V2ControlServerTest`、`ConfigStoreTest`、`AutoClassifyTaskFactoryTest`、`TaskFlowExecutorTest`、`TaskTracePortsTest`、`BasicModuleSemanticsTest` 中的新增定向用例）与定向 pytest/Playwright 测试（`tests/test_task_experimental_settings.py`、`tests/test_auto_classify_task_model.py`、`tests/test_task_error_skip_cooldown_ui.py`，覆盖浅绿/深灰两套主题及模板计算样式基准）。服务器满包红石粉场景仍待用户游戏实测确认。
