# 分类区自动扫描识别后端交接

> **已归档（历史交接记录）**：本交接基于 `0.1.0-alpha.403`，其中建议的「角色与附着槽识别」已于 `0.1.0-alpha.406` 并入主流程（详见 [分类区扫描生成流程](../task-flows/category-scan-generation.md)）。本文件仅作历史记录，不作为现行开发规范或待执行指令。

基线 `3ee96b6` · `mod_version=0.1.0-alpha.403` · 2026-12-02。本文原供接手重构时定位实现、核对协议、复验现场。已确认的分类规则见[坐标分类交接](coordinate-classification-handoff.md)，扫描主流程及各版本验证状态见[分类区扫描生成流程](../task-flows/category-scan-generation.md)。其中 `.395` 已将「跳过片内空组」并入主流程。

## 1. 背景与重构目标

在 `排版测试 02全物品.litematic` 的 15×8×68 选区中，`.403` 找对了沿 Z 每格一片的重复方向，选出第 2 片 `Z=27750` 作母版，却将 10 个储存双箱和 4 个固定漏斗都建成了储存组。第 12 片核对通过时，红石已被指向两侧漏斗，白玻璃和光滑石英也各自被分给了双箱。错误发生在判定「什么能入库、哪一格代表物品、物品归哪只箱」这三个相互依赖的步骤。

只从母版删去漏斗组，现场漏斗还会被几何核对判成多余容器。只给墙牌加方向，无法纠正被白玻璃占用的锚点。只改画布，确认和任务仍会按已保存范围读取现场。重构目标是从同一份现场证据推断储存、设施、展示和支撑的角色，并让预览、用户校正、保存重建和任务读取对每只双箱给出可对账的物品归属。

**证据边界。** 类、入口、字段及现有测试按上述 HEAD 核对。下文片号、材质、候选得分和分类输出取自题附已核实的扫描诊断与投影汇总。本工作区未找到该投影和配套原始导出，未重新回放。现有报告为 `PREVIEW`，没有图二、图三操作后的 `CONFIRM.request.scan`。图四是期望的母版角色图，不能直接当作每片实际方块或每组物品真值。

## 2. 从一次扫描到任务读取

| 阶段 | 源文件与基线行号 | 接手时从这里读 |
|---|---|---|
| HTTP 入口 | [V2ControlServer.java](../src/main/java/dev/stowling/v2/api/V2ControlServer.java) 177、243、577–598、1253 | `dispatch` 区分扫描 POST 与两个诊断 GET，`categoryScan` 校验并反序列化草稿。分类区请求体上限 2 MiB。 |
| 分派、保存 | [V2ControlServiceImpl.java](../src/main/java/dev/stowling/v2/control/V2ControlServiceImpl.java) 70、94–126、2094–2137 | `withCategoryScanner` 注入采集器，`scanCategoryZone` 选预览／确认。`performCategoryScan` 打开诊断、重读现场、调用引擎并登记结果。资源保存从 `categoryZone` 进入复用或 `SAVE` 核对。 |
| 客户端世界 | [StowlingRuntime.java](../src/main/java/dev/stowling/client/StowlingRuntime.java) 137–146；[MinecraftCategoryScan.java](../src/main/java/dev/stowling/client/automation/MinecraftCategoryScan.java) 34、50、67、118、141 | 生产注入 `MinecraftCategoryScan::read`。`readOnClient` 检查玩家、维度高度和完整加载，按 X/Y/Z 升序读非空气方块，校验双箱双方连接并折叠，补入框实体。非客户端线程提交调度，最多等 15 秒。 |
| 标记与现场关系 | [MinecraftCategoryZoneResolver.java](../src/main/java/dev/stowling/client/automation/MinecraftCategoryZoneResolver.java) 395、412、438、487、623；[CategoryScanSnapshot.java](../src/main/java/dev/stowling/v2/scan/CategoryScanSnapshot.java) 10、25 | `scanDisplays`、`appendBlockMarkers`、`appendItemFrameMarkers`、`removeDisplaySupports` 生成标记与物理位置到支撑的映射。`CategoryScanSnapshot.anchor` 缺少映射时取标记自身坐标。 |
| 扫描引擎 | [CategoryScanEngine.java](../src/main/java/dev/stowling/v2/scan/CategoryScanEngine.java) 39、181、221、292、346、366、468、519 | `preview` 投票选母版，`motherBlocks` 提取构件，`candidateChoices`、`alternatives` 选展示范围。`evaluate` 编译配置，`evaluateCompiled` 比较几何，`verifyMarkers` 生成片状态。预览内部也调用 `evaluate`。 |
| 已知布局／跨组竞争 | [ClassicDisplayLayout.java](../src/main/java/dev/stowling/v2/scan/ClassicDisplayLayout.java) 13、23、65；[CategoryScanAssignment.java](../src/main/java/dev/stowling/v2/scan/CategoryScanAssignment.java) 32、59、87 | `match` 验证经典截面的箱位和附着方向，返回支撑与附着格。`assign` 按共享候选构成的连通分量求一对一最大总分，尝试禁用已选边以检测同分替代。 |
| 母版与格式边界 | [CategoryScanDefinition.java](../src/main/java/dev/stowling/v2/scan/CategoryScanDefinition.java) 14、52、149、168；[CategoryScanBlock.java](../src/main/java/dev/stowling/v2/scan/CategoryScanBlock.java) 9、43、49；[CategoryScanJson.java](../src/main/java/dev/stowling/v2/config/CategoryScanJson.java) 13、67、96、146 | `slab`、`delta`、`withTemplates` 管片几何与模板替换。`container`、`bounds` 定义物理容器与完整占格。`validate` 是 HTTP／配置共用的扫描 JSON 白名单。 |
| 核对输出与诊断 | [CategoryScanSlice.java](../src/main/java/dev/stowling/v2/scan/CategoryScanSlice.java) 9；[CategoryScanResult.java](../src/main/java/dev/stowling/v2/scan/CategoryScanResult.java) 6；[CategoryScanDiagnosticLog.java](../src/main/java/dev/stowling/v2/scan/CategoryScanDiagnosticLog.java) 45、57、72、107、120 | `begin`、`Capture.observe`、`stage`、`finish` 分别保留请求、现场、推断步骤和结果。`bindings` 是可消费的有效绑定。逐组真实物品输出见诊断的 `SLICE_CATEGORIES`。 |
| 保存重建与模板归属 | [CategoryScanEngine.java](../src/main/java/dev/stowling/v2/scan/CategoryScanEngine.java) 536、548、577、675、687、699；[ConfigStore.java](../src/main/java/dev/stowling/v2/config/ConfigStore.java) 499；[ConfigValidator.java](../src/main/java/dev/stowling/v2/config/ConfigValidator.java) 1874；[CategoryZoneTiler.java](../src/main/java/dev/stowling/v2/model/CategoryZoneTiler.java) 108 | `savedBindings` 依有效片及未跳过组重建。配置加载比较重建结果。`templateFor` 在完整等长且无跳组时按序号定位，有跳组时按绑定 ID 回查。 |
| 任务运行与分类 | [MinecraftCategoryZoneResolver.java](../src/main/java/dev/stowling/client/automation/MinecraftCategoryZoneResolver.java) 192、218、230–253、279；[CategoryZoneClassifier.java](../src/main/java/dev/stowling/v2/category/CategoryZoneClassifier.java) 39、48、71；[DirectBlockIdCategoryRule.java](../src/main/java/dev/stowling/v2/category/DirectBlockIdCategoryRule.java) 29、55；[ColumnCategoryMatcher.java](../src/main/java/dev/stowling/v2/category/ColumnCategoryMatcher.java) 29、67、186、236 | `resolveBindings` 采集现场，按有效绑定和站位分段找母版、平移标记。`CategoryZoneClassifier.prepare` 做排除与重复参照，`resolvePrepared` 解析物品并按调用方式处理追加绑定。普通 `DIRECT_BLOCK_ID` 启用列冲突检查，显式标记来源另有解析分支。 |

## 3. 接口、母版与画布契约

### 3.1 同一 POST 的两次读取

`POST /v1/category-zones/scan` 顶层只接受 `area`、`scan`、`categoryOptions`，其中 `area` 必填。`PREVIEW`、`CONFIRM` 是服务端记录的操作名。区域用两个含端点的整数角，可反向填写；点用 `{x, y, z}`。以下是按报告坐标换算的预览请求示例。

```json
{
  "area": {
    "firstX": -46818, "firstY": 132, "firstZ": 27749,
    "secondX": -46804, "secondY": 139, "secondZ": 27816
  },
  "scan": null
}
```

| 操作 | 请求及处理 | 响应与消费 |
|---|---|---|
| `PREVIEW` | `scan` 为 `null` 或省略，可带全局 `categoryOptions`。读取现场，生成母版，并立刻逐片核对。 | HTTP 200 的 `CategoryScanResult` 直接包含 `scan`、`bindings`、`diagnosticId`。`scan.templates` 是可编辑原型，`bindings` 已展开至有效片和实际储存目标。 |
| `CONFIRM` | 原 POST、同一 `area`，以**完整编辑后的 `scan` 对象**替换 `null`，携带生效的 `categoryOptions`。重读现场，直接 `evaluate` 用户母版；`withTemplates` 清除旧片结果。不会再投票或重选锚点。 | 同一响应结构。保留所提交的母版构件、按生效配置编译模板、重新生成 `scan.slices` 与 `bindings`。部分失败可返回 200；全片无效也可返回可编辑母版及 `bindings: []`。世界读取／请求校验失败走错误响应。 |
| 保存资源 | 创建分类区 `POST /v1/category-zones`，修改已有区 `PUT /v1/category-zones/{id}`。保存请求的 `overallArea` 对应 `scan.area`，请求的 `bindings` 描述**母版组**，供 Service 编译，详见 API 保存用例。与 `expansion` 互斥。 | 新资源或无法复用时按 `SAVE` 重读；无有效绑定拒绝保存。落盘的是独立的 `scan` 及展开后的 `zone.bindings`。重开不填补失败片，也不为跳过的组补箱。 |

按 `diagnosticId` 查询 `GET /v1/category-zones/scan-diagnostics/{id}`；列表为 `GET /v1/category-zones/scan-diagnostics`。会话保留最近 3 份详情，单份最多 1024 条阶段，超出记入 `droppedStages`。排查先看 `request.scan` 和 `world`，再沿 `LAYOUT_CANDIDATES → MARKER_CANDIDATES → FINAL_TEMPLATE → SLICE_MARKERS → SLICE_CATEGORIES → SLICE_RESULTS` 对照。几何已失败的片不会产生分组标记核对；跨组归属冲突可在进入分类器前返回。日志会清理自定义名称，按组 UUID 和世界坐标关联。

### 3.2 字段字典与校验位置

| 字段 | `.403` 存储语义与约束 |
|---|---|
| `scan.area / dimension / axis / step / templateIndex / sliceCount` | 总体积 ≤65536 格，维度非空白，轴 `X` 或 `Z`，正步长。片数等于轴长除以步长向上取整，范围 2–256；母版索引从 0 起且小于片数。最后一片裁至总选区，各片相对母版位移为 `(index-templateIndex)×step`。核对要求现场同维度、同范围。 |
| `templates[]` | 1–256 个 `CategoryBindingDefinition`，组 `id` 为唯一 UUID。`markerArea` 圈物品物理位置；`storageArea` 圈完整容器，两者均在母版片内。`ruleId`、`ignoredMarkerBlockIds`、`containerOverrides`、`wholeStorage`、`storagePolicy`、`standingArea`、`standingPlan`、`name`、`optionsEnabled`、`categoryOptions` 沿用绑定模型。启用组独立设置时按组编译，否则继承全局；扫描核对要求 `DIRECT_BLOCK_ID` 和标识物模式 `marker`。每个预期储存容器恰属一个组。 |
| `blocks[]` | 最多 4096 条母版实际构件或框实体。`position`、`blockId`（命名空间 ID）、`kind`、`facing`、`partner`、`turns`、`upper`、`displaySupport`。`kind` 限 `chest/single/barrel/slab/stairs/checker/direct/glass/quartz`，`facing` 为六向，`turns` 归一到 0–3，`upper` 表达上半砖。`partner` 可空，非空须同 Y 且水平曼哈顿距离为 1；两半都在母版内，均不能与其他构件重叠。`displaySupport` 可空、指本格或三维曼哈顿距离为 1 的邻格，允许指向选区外。`storageBlocks` 以白名单 ID 和储存范围取完整箱体；几何比较使用主格、配对、ID 和朝向。 |
| `markerAnchors` | **组 UUID → 母版世界坐标列表**，最多 256 组，每个存在的条目 1–64 点，点落在母版内。整个映射可空，组无锚点时删除该键，`"组UUID": []` 非法。与现场快照的同名成员不同，后者是**物理标记坐标 → 当地支撑坐标**。 |
| `attachmentSlots` | **组 UUID → 单个母版世界坐标**。最多 256 组，每组最多一个槽。组必须恰有一个 `markerAnchors` 支撑点，两点三维曼哈顿距离恰为 1，恰好围成该组的 `markerArea`。空预留格不占用 `blocks`。缺少这两张映射的旧母版读作空映射。 |
| `slices[]` | 未核对草稿可为 `[]`；有结果则须恰好 `sliceCount` 条，`index` 严格按顺序，`origin` 为该片最小角。`reason=""` 表示通过，`skippedTemplateIds` 可列该片缺有效分类目标的组，必须是不同的已知 UUID，不能跳过全部。失败 `reason` 非空，跳组列表须空。旧片缺少该列表读作 `[]`。 |
| `canvasSize / unassignedStations` | 可选画布尺寸 `{columns,rows}`，各 1–4096。未关联站位列表元素为 `{standingId,position}`，JSON 要求字符串 ID 和整数点，最多 65536 项，缺省为空列表。它保留在母版编辑数据里；只有组内关联的站位计划会随 `runtimeBinding` 平移并分给相应储存目标。 |

`matchesMarker` 先以平移后的 `markerArea` 筛物理坐标，组无锚点或有显式槽时通过该层范围筛选。有锚点而无槽时，以 `world.anchor(marker)` 匹配；支撑落在本组储存容器上则改取标记自身格。区域内未被任何组锚点占用的独立标记也会保留，用以发现真实冲突。其后 `displayItems` 在**已筛出的**标记中优先只取附着格上的标记，该格无标记时保留原列表。即使物理支撑连到组内，范围外的侧挂框也进不来。浏览器的 `blocks[].displaySupport` 不会取代重读的现场关系。

### 3.3 保存复用与任务读取

- `reuseVerifiedSlices`（577–627）只复用**已有资源**的完整片结果。总选区按范围等价比较；维度、轴、步长、母版索引、片数、整个 `blocks` 列表、两张组坐标映射必须相同。按模板顺序比较数量、ID、请求和编译后的识别／储存范围，以及编译后的容器覆盖和规则 ID。仅 `DIRECT_BLOCK_ID` 可复用。
- `sameRecognitionOptions`（630–673）要求前后生效识别模式均为 `marker`；比较忽略物品列表、排除坐标、重复块规则、多物品绑定启用状态，以及启用时按序比较目标类型、物品列表、标记 ID 或目标坐标。仅改储存策略、组名、站位、未关联站位或画布尺寸时可用旧片结果和新模板调用 `savedBindings`。申请中的 `slices` 不能证明新几何已经核对。
- 任务 `resolveBindings` 对扫描总区一次 `scanDisplays`，分段扫描有效绑定的实际储存范围，由 `CategoryZoneTiler.templateFor` 找出母版组，用轴向坐标差还原 `delta`。再筛当前绑定范围、`matchesMarker`、已保存的储存区占格、任务来源及排除坐标，调用 `displayItems` 后统一分类。运行时读各片当下的物品，保留普通／显式来源和多物品追加的原有语义。预览的 `verifyMarkers` 使用 `resolvePrepared(..., false)` 核对自动分类，不能将其诊断当作任务已执行的结果。

### 3.4 正在调整的画布行为与后端边界

以下是前端协作目标及 `.403` 的触发路径。后端验收看提交的母版和读回的绑定，画布验收看图标、徽标和编辑状态。

| 场景 | `.403` 现象与前后端约定 |
|---|---|
| 图三，附着块移动到双箱上方 | 现场箱为一条 `minecraft:chest`，主格 `(-46807,132,27750)`，副格 `(-46806,132,27750)`，朝北。`changeBlocks` 平移旧支撑点，`update` 检查两半是否被 `supports` 指到。当 `layoutCells` 为空时，支撑判定可给整箱赋 `displayArt="direct"`，宽度仍为两格。画布优化目标是保留双箱图形，把支撑画成徽标。确认 payload 仍须为一条配对记录，保留真实 ID、朝向与副格。 |
| 图二，替换 `r0c7` 白玻璃 | 第 7 组唯一锚点和单格 `markerArea` 同在 `r0c7`。只换 `blocks` 后 `inSlot` 仍会重画 `direct`，模型又会把原组锚点带入提交。若意图是解除展示角色，必须重定向这组的范围及锚点、同步处理槽，或移除此组并重新安排储存归属。单删锚点会退回按原范围读白玻璃。仅改材质和改角色应有各自明确的编辑结果。 |
| 空槽与核对状态 | 空的支撑／附着位置可通过组映射显示。前端应保留真实世界坐标和组 UUID；重画范围时清理失效配对。只改角色映射也应使旧核对失效。`.403` 的 `verificationFingerprint()` 比较范围、构件及组识别设置，漏掉两张组映射；服务端保存已直接比较二者。可沿用现有字段做状态比较。 |

前端定位见 [coordinate-scan.js](../src/main/resources/stowling-web/coordinate-scan.js) 的 `scanPayload`（186）、`verificationFingerprint`（283）、`update` 的角色绘制（341–406）、`changeBlocks`（461–499）及 POST（556）；提交字段见 [coordinate-editor-model.js](../src/main/resources/stowling-web/coordinate-editor-model.js) 的 `payload`（370–404）；图标选择见 [coordinate-scan-canvas.js](../src/main/resources/stowling-web/coordinate-scan-canvas.js) 542–570。现有一次预览不足以证明某一次拖动实际提交了哪条记录。

## 4. 从 68 片现场追到首个失败原因

### 4.1 采集与骨架投票

坐标按用户图一的 `r/c`：`X = -46818 + c`、`Y = 139 - r`。报告片号 `n` 从 1 起，`Z = 27749 + (n-1)`；JSON `slice`、`index` 和投影局部 `z` 都从 0 起。`WORLD` 的 3570 条构件、3917 个物品标记、333 条附着关系统计的是**整个选区**。一个双箱占两格但只产生一条配对记录。展示框有实体和朝向，空气方块也可与框共处一格。分类物品的 ID 可能来自框内容、架上物品、盆栽植物或普通方块的 `getCloneItemStack`。

1. **物理容器入口。** `CategoryScanBlock.container()` 精确匹配 `minecraft:chest`、`minecraft:trapped_chest`、`minecraft:barrel`、`minecraft:hopper`、`minecraft:shulker_box`。漏斗绘图 `kind=quartz` 仍投票；染色潜影盒、铜箱系列、投掷器、发射器、合成器和堆肥桶不在该表。物品标记的范围更广，例如 `Z=27805` 的 `minecraft:copper_chest` 被识别成普通双箱的分类物品。
2. **布局竞争。** `preview` 遍历 X/Z 及从 1 到轴长一半的步长，丢开空布局和双箱跨片的片。`shapeKey` 比较平移到同一基准的 `position + partner + blockId + facing`。出现次数**严格超过总片数一半**的形状进入核心。在包含全部核心的布局里取条目最少者，再取该布局第一片。没有核心时取唯一频次领先且至少出现两次的完整布局。候选按 `hits × 核心条目数`、`hits` 降序再按 `step` 升序；跨轴同分同命中报歧义。
3. **本例母版。** Z/1 得 `mother=1, hits=68, count=68, score=952`，即 68×14。Z/2 同为 952，但只命中 34 片。第 1 片 `r3c13` 是可投票的木桶，第 2 片是堆肥桶，后者所属布局容器更少。选母版时只看骨架；该母版在后续第 10 组标记核对仍失败。
4. **四个误作目标的漏斗。** 第 3、4、13、14 组依次位于 `(X,Y)=(-46818,138)、(-46818,139)、(-46804,138)、(-46804,139)`，各为 68/68 漏斗。`bounds()` 在 `partner=null` 时起点等于终点。第 3 组选 `r1c1`（68,000,015），第 4 组竞争后得 `r0c1`（34,000,007）；右侧同类。即使删掉模板，对**所有白名单容器**做差异核对仍会重新遇到这些漏斗。投票、豁免和保存重建需共用储存角色结论。

### 4.2 展示位候选与预留槽

- **已知布局。** 仅 `step=1` 尝试 `ClassicDisplayLayout.match`。`SIDE` 写死 19 列相对截面中的七组箱位，再镜像得到同平面、指定高度的 14 个双箱；要求每箱 `kind=chest` 且有 `partner`，两格展示位置都在片内，已有支撑的现场附着方向须相容。本例 14 条记录中有 4 个单格漏斗，未命中。通用路径只生成组锚点和包络范围，**不写预留槽**，整张 `attachmentSlots={}`。`motherBlocks` 仅提取母版实际构件，可标识跨片可见支撑，不能凭其他片的展示框补出虚构构件。
- **通用候选。** 沿重复轴保持箱的深度，在截面上横向各扩一格、高度上下各一格，裁到母版、扣除储存体。`candidateEvidence` 先应用指定坐标／摆放物品排除。对每个候选，把所有片的标记和现场逻辑锚点投影回母版，统计覆盖的不同片、不同物品和物理位置。附在本箱上的内容用自身格作候选；正上方的独立标记可扩入范围以暴露冲突。评分为 `覆盖片数 × 1,000,000 + min(不同物品数,256) × 8 − 到箱体的曼哈顿距离`。多覆盖一片足以盖过多样性整项，68/68 装饰可赢过实际变化的展示位。
- **跨组分配。** `CategoryScanAssignment.assign` 优化全体总分，竞争可使单组落在第二、第三选择。`alternatives` 还可为非歧义组补入能覆盖新片的未占锚点。等价最优或无法完整一对一分配时标记歧义，扩大识别范围供校正，省略该组锚点。`ambiguous=false` 只说明当前目标函数区分了方案，不能证明箱与物品的业务归属正确。

| 图一位置 | 投影／母版及已核实效果 |
|---|---|
| `r0c7` → 第 7 组 | `(-46811,139,27750)` 为白色染色玻璃，无配对、无支撑。68/68 只有这一物品，得 68,000,007。竞争的动态 `r0c4` 得 66,000,263，最终归第 6 组。组 `2cd0358f-26f5-4d95-ad2f-86966f2244fa` 的唯一锚点及范围均在玻璃格。 |
| `r3c13/c14` → 第 12 组 | 母版分别为堆肥桶、光滑石英。c13 的动态候选实际范围 c12–13，投影有 27 种非空气方块，得 67,000,383；c14 光滑石英 68/68 得 68,000,007 并当选。于是左邻展示用容器失去豁免，成功片又把光滑石英分箱。图四要求清空 c14 是角色要求，坐标轴方向正确。 |
| `r1c2` → 第 6 组候选 | 母版是上半橡木台阶，`kind=slab, upper=true`。投影 41 种非空气方块，覆盖 65/68，得 65,000,359，未选中。有些片还由该格支撑 c3 的框。单看母版材质看不出可替换展示角色。 |
| `r1c11/c12` → 第 10 组 | 母版是朝西的云杉墙牌与方解石，两条构件 `displaySupport=null`。锚点在 c12，得 68,000,247；c12 有 60 片方解石，范围为 c11–12。其他片 c11 有侧挂框。图四画 `r1c13` 展示、c12 附着；照图只存这两格会在范围筛选时排除 c11。 |

### 4.3 实物支撑、分类去支撑与空格

`MinecraftCategoryScan.displaySupportDirection` 从方块状态找邻格，可向选区外写 `displaySupport`；它调用 `supportDirection`，还补充直立火把等显示情况。分类端 `removeDisplaySupports` 对 `PLACED_ITEM`／`FLOWER_POT` 还要求能算方向、支撑处已有普通标记且现场 `canSurvive`，才记录关联并删除**该位置**的支撑物品。`.403` 的 `supportDirection` 有墙上火把、按钮、墙珊瑚扇等分支，缺墙牌。带物品的框按朝向反向一格找支撑，去掉当地普通支撑标记，保留框中物品；空框在满足区域及占位条件时可提供附着关系，物品数仍为零。总区边缘的框还可能按支撑坐标采入，核对与运行应使用同一坐标约定。

| 图四／现场格 | 跨片证据与 `.403` 输出 |
|---|---|
| `r0c1/c13`、`r7c0/c14` | 母版均为红石线。上沿两格各有 34 片红石线、34 片红色混凝土；线分别指向下方 `r1c1/c13` 的石英楼梯，又分别是第 4、14 组三维锚点。下沿两格各有 34 片线、34 片投掷器，母版支撑落在 `Y=131`（选区外）。画布可画附着图标；这些格没有组级预留槽。 |
| `r1c4/c10` | c4 方块均为空气但有 4 个朝下框；c10 有 2 片向下尖状方块。母版均无构件，第 6、8 组范围已覆盖，缺显式槽。 |
| `r3c2/c12` | c2 有 24 个朝东框；c12 有 18 个朝西框及 4 片按钮或墙上火把。母版均空，第 2 组范围包含 c2，第 12 组因选 c14 而丢失 c12–13。 |
| `r6c2/c4/c12` | 分别有 7、8、30 个框，另有 28、12、3 片非空气方块。母版均空，第 1、5、11 组范围已覆盖，均无预留图标。 |
| `r6c10` | 7 个朝上框，另有 31 片非空气方块。母版这里已有朝上 `minecraft:item_frame`、`kind=checker`，支撑 `(-46808,132,27750)` 即 `r7c10` 方解石；第 9 组从框读到 TNT。这格已正确，可作为保留样本。 |

### 4.4 逐片核对与 68 片完整对账

`evaluateCompiled` 先取 `storageBlocks`，按片平移，以 `difference` 核对预期容器是否完整、现场有无额外容器。`displayContainer` 只豁免与储存范围不相交、又被识别区完整包含的容器。`corridorFloors` 根据底部双侧相向且同高的锚点取两端中间的地板，`corridorFixture` 豁免地板内设施，或紧贴地板下一格、上方现场有容器的漏斗。本例第 5、9 组夹出的地板在 c5–9、`Y=132`，走廊木桶／潜影盒在 `r6c7`、`Y=133`。这 8 次超出豁免；`r3c13` 另有 3 次因错误展示范围而超出豁免。

通过几何后，每个实际目标生成一个 `runtimeBinding`，传入一个 `ContainerTarget`，双箱副格保留在 `partner`。先跨已规划组统一 `prepare`，再按片 `verifyMarkers` 排查标记是否归属多个组，随后调用分类器。普通 `DIRECT_BLOCK_ID` 要求同列只有一种不同物品。`pairingAxis` 只看目标主格，单目标三轴跨度均为 0，故这一绑定的所有标记共用 `ColumnKey(ALL,0)`。第 10 组即使横跨两个 X 也会报「同一列」。冲突坐标取该键首个标记，外层「识别起点」取 `markerArea` 第一角，两者可分别为 X=-46806、-46807。冲突或几何失败均跳过整片，后续片世界坐标保持原位。

下表覆盖第 1–68 片，每片出现一次，以 `SLICE_RESULTS.reason` 的**首个失败原因**分组。片号为闭区间。原报告没有给出所有成功组的完整物品清单。

| `.403` 结果 | 报告片号（从 1 起） | 片数 | 对账依据 |
|---|---|---:|---|
| 母版外容器 `r3c13` | 1、4、5 | 3 | `(-46805,136,Z)` 依次为木桶、单箱、单陷阱箱。第 12 组错误选 c14，三者均进入容器差异。 |
| 母版外容器 `r6c7` | 8、10、24、26、40、42、56、58 | 8 | `(-46811,133,Z)`，共 4 个木桶、4 个未染色潜影盒。现有汇总未将两种 ID 逐片对应，不能按奇偶猜测。 |
| 第 10 组多物品 | 2、3、6、7、9、13 | 6 | c12 方解石与 c11 的云杉、白桦、深色橡木、红树、绯红、竹告示牌依次并存。范围保留独立标记，没有墙牌方向／固定槽化解。 |
| 第 9 组多物品 | 11、17–23、53–55 | 11 | `(-46808,132..133,Z)` 上下两格。11、17 为方解石＋灵魂灯笼／海泡菜；18–22 为石英楼梯＋五种珊瑚扇；23 为紫颂花＋线；53–55 为方解石＋三种涂蜡铜灯笼。无第 9 组槽，`displayItems` 保留两条。 |
| 片有效（含部分空组与已知错绑） | 12、14–16、25、27–39、41、43–52、57、59–68 | 40 | `reason=""`。第 12 片 `Z=27760` 出现「白色染色玻璃 → 顶排 c5–6 双箱」「光滑石英 → 右侧 r2 双箱」「红石 → 左右漏斗」，第 4、8、14 组通过 `skippedTemplateIds` 略过。 |
| **合计** | **1–68** | **68** | **40 有效，28 异常。容器差异 3＋8＝11，物品冲突 6＋11＝17。** |

诊断复验应同时对照三处数据：`SLICE_MARKERS.groups` 的 `templateId/markerArea/storageArea/markers`，`SLICE_CATEGORIES.categories` 中的真实物品和目标，以及 `result.scan.slices` 的片状态／跳组。每次新预览会生成组 UUID；跨预览以片号和两半箱位对应，再用当次 UUID 串联日志。预览里的组号随骨架变化，原第 7 组不能直接按数组下标对应新实现。

## 5. 建议的重构顺序与决策点

### 5.1 各阶段如何交接数据

| 推荐阶段 | 实现边界 | 交给下游的结果及检查办法 |
|---|---|---|
| 1. 现场采集 | 沿用客户端线程的 `readOnClient / scanDisplays`。分别保留物理容器（含配对）、标记来源及实际物品、物理坐标到当地支撑的关系。先核实墙牌及地面／侧面／倒挂构件的状态和存活条件。 | 一次采集可供多种推断复验。空框提供方向，带物品的框提供物品；独立同材质支撑仍可在别处分类。 |
| 2. 重复截面与储存角色 | 继续以几何寻找轴和步长，把「反复出现」作为布局证据，再按已确认的箱组及设施关系决定储存角色。在这个 15 列截面先验证 10 个双箱和 4 个固定功能漏斗能被区分；保留其他布局中以漏斗为合法储存的可能性。 | 预览投票、`storageBlocks`、逐片差异以及 `savedTargets` 使用同一角色约定。4 个功能漏斗留在实际构件中，既不生成绑定，也不在下一阶段重新变成额外储存。 |
| 3. 展示候选与归属 | 分开比较跨片静态结构、物品／展示形式变化、真实附着方向及与箱体的相邻关系。保留每项证据、覆盖的片和发生竞争的组。先约束哪些候选可负责该箱，再做跨组分配，避免只换一个覆盖分常数。 | 用 `r0c7` 白玻璃、`r3c14` 光滑石英和 `r1c1` 石英楼梯分别验证静态装饰、需留空、静态但可作展示支撑三种情况。证据相持时保留可校正歧义。 |
| 4. 附着与预留槽 | 从多片观察归纳支撑／附着格，区分「母版碰巧有实物」和「模板声明可放物品」。能由相邻两格准确表达的组沿用 `markerAnchors + attachmentSlots + markerArea`。同步核对物理坐标、附着方向与组归属。 | 对空母版槽也可显示预留并逐片取本地物品。若同组需要跨三格或多个附着位，先决定字段和范围语义，再同步升级严格 JSON、配置读取、前端提交、核对和任务消费。 |
| 5. 走廊和展示容器 | 分别声明重复储存目标、动态展示容器、走廊设施的**位置与高度**。识别区豁免须包含该实际展示容器，保留储存优先级，功能设施豁免须限定到已确认位置。 | 回放 `r6c7` 的 8 次设施、`r3c13` 的 3 次展示，另插一只真正越界的额外箱和一个缺半的预期双箱，两者仍应报错。仅全局扩大走廊高度或白名单会掩盖后一类问题。 |
| 6. 逐片核对、保存与运行 | 保留先查容器差异、再按物理标记归组的顺序。仅用确认过的槽或现场关系消除支撑重复；两个独立不同物品仍交给冲突规则。核对、保存重建、运行时使用同一套已确认角色，保留任务自身的来源和选项。 | 对每片比较实际 `itemId → (储存主格,partner)`，记录跳组、意外绑定、遗漏绑定及首个失败原因。确认、重开、运行重新读现场后都应对上各自片的物品；改变一片的展示内容只影响该处现场读数。 |

**应先由用户拍板的三件事**

1. **图四与侧挂框的归属。** 指明 `r1c13`、`r1c12`、物理 `r1c11` 的框／墙牌最终属于哪只双箱，`r1c2` 支撑 `c3` 框时同样给一个实际切片例子。需给出「物品格、支撑格、双箱两半」；若三格都须参与，当前固定二格槽无法表达。
2. **已知模板和通用推断的优先级。** 是先限于用户确认的 15 列 10 双箱截面，还是让未知布局也启用跨片推断？箱位吻合而附着方向冲突时，是转通用分配、提示校正，还是保留某个固定关系？用既有 19 列 14 双箱和这份 15 列样本分别定预期。
3. **静态格及设施的角色。** 图四要求 `r3c14` 留空、`r1c1` 可作展示格，但两处各自都是 68/68 同材质。须明确何时静态格可作支撑或直接展示，何时应从识别排除，哪些漏斗／走廊位只属设施。把该决定落实为位置与角色样例；待确认组保留缺口，避免凭材质 ID 排除整区。

### 5.2 项目实施约束

下一轮实现前先更新[分类区扫描生成流程](../task-flows/category-scan-generation.md)，写明主流程顺序、输入输出、完成／失败及中断条件，记录新策略标识、唯一配置字段、影响阶段、与其他策略的关系和「待验证」状态。此次交接没有指定新字段名。新策略归属**当前分类区坐标资源底部的「实验性设置」，默认关闭**。启用后，同一资源的预览、确认、保存和运行读取应按声明的差异执行；关闭时新草稿不得改变 `.403` 基线。若策略状态影响已有片结果，缓存复用判断须包含该状态，避免跨策略复用。

在 HTTP／配置／用户输入／游戏实时状态边界做校验，内部按已校验的契约传递。比较现有几何、角色字段和片结果即可，无需另设摘要校验。共用解析器的差异限定在目标资源，避免传播到手动分类区、其他扫描资源或任务。验证覆盖关闭／开启／另一个资源隔离；新实验不要复用已退役的 `scanSkipEmptyMarkerGroups`。由用户游戏验证并明确同意合并后，再更新流程状态并清理已退役分支和开关。

## 6. 定向测试与开工验收

### 6.1 已有测试入口

下面是仓库里可直接调用的测试。每行命令均从仓库根目录在 Windows PowerShell 5.1 运行，按实际改动选取对应行。本次文档交接未执行这些命令。

| 范围／实际覆盖 | 定向命令 |
|---|---|
| [CategoryScanEngineTest.java](../src/test/java/dev/stowling/v2/scan/CategoryScanEngineTest.java) · 母版与现场物品、两轴映射、镜像槽、动态展示容器、走廊、空组、冲突、重建与免重扫。重点看 47、136、394、447、578、672、908 行。 | `.\gradlew.bat test --tests dev.stowling.v2.scan.CategoryScanEngineTest` |
| [CategoryScanAssignmentTest.java](../src/test/java/dev/stowling/v2/scan/CategoryScanAssignmentTest.java) · 候选竞争、同分歧义、全局最优挤出先选项。 | `.\gradlew.bat test --tests dev.stowling.v2.scan.CategoryScanAssignmentTest` |
| [MinecraftCategoryZoneResolverTest.java](../src/test/java/dev/stowling/client/automation/MinecraftCategoryZoneResolverTest.java) · 现场方向、局部剔除支撑、框、盆栽、架子与展示容器本体。 | `.\gradlew.bat test --tests dev.stowling.client.automation.MinecraftCategoryZoneResolverTest` |
| [CategoryZoneClassifierTest.java](../src/test/java/dev/stowling/v2/category/CategoryZoneClassifierTest.java) · 排除、跨组重复参照、独立／全局多物品绑定。 | `.\gradlew.bat test --tests dev.stowling.v2.category.CategoryZoneClassifierTest` |
| [DirectBlockIdCategoryRuleTest.java](../src/test/java/dev/stowling/v2/category/DirectBlockIdCategoryRuleTest.java) · 列匹配、双箱副格、冲突、显式来源。 | `.\gradlew.bat test --tests dev.stowling.v2.category.DirectBlockIdCategoryRuleTest` |
| [V2ControlServerTest.java](../src/test/java/dev/stowling/v2/api/V2ControlServerTest.java) · POST 预览／确认／保存、保存读取次数，诊断失败与任务隔离。只选扫描方法。 | `.\gradlew.bat test --tests dev.stowling.v2.api.V2ControlServerTest.savingScansRechecksTheWorldWithoutFillingHoles --tests dev.stowling.v2.api.V2ControlServerTest.scanDiagnosticsRetainFailedReadsAndStayOutOfTaskRuns` |
| [CategoryScanPersistenceTest.java](../src/test/java/dev/stowling/v2/config/CategoryScanPersistenceTest.java) · JSON 形状、母版和绑定一致、跳组及旧片兼容、保存重开。 | `.\gradlew.bat test --tests dev.stowling.v2.config.CategoryScanPersistenceTest` |
| [CategoryScanDiagnosticLogTest.java](../src/test/java/dev/stowling/v2/scan/CategoryScanDiagnosticLogTest.java) · 世界、候选、部分失败、日志保留与敏感字段清理。 | `.\gradlew.bat test --tests dev.stowling.v2.scan.CategoryScanDiagnosticLogTest` |
| [CategoryOptionsPersistenceTest.java](../src/test/java/dev/stowling/v2/config/CategoryOptionsPersistenceTest.java) · 若调整实验配置入口，用已有旧开关迁移测试守住请求边界。 | `.\gradlew.bat test --tests dev.stowling.v2.config.CategoryOptionsPersistenceTest.retiredScanOptionIsRejectedInRequestsAndConsumedOnlyAsALegacyBoolean` |
| [test_coordinate_scan_editor.py](../tests/test_coordinate_scan_editor.py) · 正式编辑器的母版提交、核对、重开、空槽与真实构件分离。 | `pytest tests/test_coordinate_scan_editor.py` |
| [test_scan_diagnostics.py](../tests/test_scan_diagnostics.py) · 扫描报告首因、原始数据及导出。 | `pytest tests/test_scan_diagnostics.py` |
| [test_coordinate_scan_template.py](../tests/test_coordinate_scan_template.py) · 离线画布交互样例，涉及图标／双箱操作对齐时选用。 | `pytest tests/test_coordinate_scan_template.py` |

### 6.2 建议新增的回归与验收记录

1. **固定旧基线。** 用原报告 `world.blocks/markers/attachments` 重建 `.403` 快照，用配套投影补核方块状态与空框。先对上 Z/1、母版第 2 片、14 组、四个漏斗位置和第 4.4 节全部片号。早期流程文档中「40 片／560 双箱」是另一个 14 双箱布局的回放，不能当作本样本的 40 个有效片。
2. **为 68 片逐箱建立真值。** 以 68 片×10 个真实双箱列出 680 个“片、箱位”格，允许标注空组、应报冲突或待确认。每格登记实际标记坐标／来源／物品 ID、支撑坐标、目标主格和副格、用户期望与算法实得，比较期望和实得的集合差。侧挂框等未拍板的格单列，不能填写推测结果。既查遗漏和错箱，也反查四个功能漏斗从未成为储存目标。`68/68` 通过或绑定总数相同都不足以验收。
3. **逐类复验异常和静默错绑。** 复用第 4.4 节片号检查 3+8 个容器豁免、6+11 个物品冲突各自的角色判定；抽出第 2 片第 9 组 TNT、第 12 片的白玻璃／石英／红石和 `Z=27805` 铜箱正例逐项比箱位。原先“片有效”的 40 片也须逐组比较。保留真实独立双物品冲突、缺箱、多余箱、部分组空和整片空的对照例。
4. **贯穿编辑与运行。** 对同一已确认母版走 `PREVIEW → 改角色 → CONFIRM → 保存 → 重开 → 任务读取`。验证双箱两半、真实物品坐标、预留槽及空组跳过的往返；换材质和解除 `r0c7` 角色分别断言提交内容。只改组映射应重核，只改策略／名称等允许免重扫的字段应复用原片状态。读取时更换某片展示物，断言它指向本片双箱。
5. **隔离与游戏确认。** 开关关闭须复现已确认主流程及本样本旧输出，开启时验逐组差异；同次运行再读另一个关闭的扫描区和一个手动区。保留 19 列经典布局及 X/Z 互换样例。用户拿到逐箱对账和未决位置后在游戏确认。当前证据支持算法诊断，完整投影、原始报告、编辑后的确认请求和争议箱位真值仍是完成现场验收的输入。
