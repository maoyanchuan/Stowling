# Web 控制台 UI 开发规范

本文件补充根目录 `AGENTS.md`，适用于 `src/main/resources/stowling-web/` 及 `docs/ui/` 的全部控制台界面与离线模板改动。

## 修改前必读
- 公共规范与离线对照基准：`docs/ui/settings-ui-standard.md`、`docs/ui/task-ui-prompt.md`、`docs/ui/settings-standard.html`（通过“任务／坐标”选项卡切换，公共离线资源位于 `docs/ui/shared/`；原始视觉稿位于 `docs/ui/previews/settings-soft-utility-preview.html`）。
- 正式共享外壳：`theme.js`、`common.js`、`styles.css`、`workbench.css`（全站固定侧栏 `#app-sidebar`、移动抽屉 `#app-drawer`、点阵页头 `.topbar`、独立滚动区 `.console-scroll` / `.console-canvas` 与双主题变量）。
- 正式业务页面：
  - 状态概览／背包／库存／账号／登录：`index.html`、`backpack.html`、`storage.html`、`accounts.html`、`login.html`、`auth.css`；
  - 任务页：`tasks.html`、`pickup-task-settings.css`、`settings-ui.js` 及本次涉及的任务脚本；
  - 坐标页：`coordinates.html`、`coordinate-editor.css`、`coordinate-scan.css`、`coordinate-editor.js`、`coordinate-editor-model.js` 及相关脚本。

## 共享外壳、模板复现与样式契约
- 全站正式控制台页面与离线标准模板统一采用 **Soft Utility（柔和工具风）+ Fixed Sidebar（固定侧栏）** 架构：
  - **双主题配色**：
    - `浅绿`（`data-theme="green"`）：浅亚麻底 `#eeefe7`、暖白悬浮卡片 `#fffef8`、深青强调 `#2d5b63`、鼠尾草侧栏 `#e4e8de`、点阵页头／外缘 `#c3cdbe`，不使用毛玻璃或重阴影；
    - `深灰`（`:root` / `data-theme="gray"`）：纯中性炭灰 `#17181a`、侧栏 `#1c1e21`、悬浮卡片 `#222427`、中性浅灰强调 `#c6cad2`、中性开关与选中态，**严禁在深灰主题引入绿色或薄荷色相**。
  - **固定侧栏与独立滚动**：桌面 ≥1024px 为 240px（支持底部按钮收起至 64px 并通过 `stowling.sidebar` 持久化），768–1023px 自动切为 64px 图标栏，≤767px 通过页头按钮呼出 `<dialog id="app-drawer">` 导航抽屉；正文在 `.console-scroll` 内独立滚动，宽屏外缘保留点阵边框（内容区上限 `1680px`）。
  - **新增页面接入**：任何新增主控制台页面必须复用 `#app-sidebar` / `#app-drawer` / `.console-workspace` / `.topbar` / `.console-scroll` / `.console-canvas` 外壳并引入 `theme.js`（首屏阻断恢复主题与侧栏收起态）、`workbench.css` 与 `common.js`，不得再恢复旧版顶部横向导航条。
- 正式任务页和坐标页的卡片、双栏悬浮布局、设置行、下拉框、开关、展开箭头、主题与动画，均按 `docs/ui/settings-standard.html` 对应选项卡对齐，不另创一套 UI；
  未经用户明确要求，不将 `docs/ui/shared/` 中的离线模板资源直接接入正式页面或执行流程。
- 模板中的任务名称、地区、坐标、选项说明和数值均为示例；正式页面必须使用真实字段、接口和业务逻辑，不得直接复制示例数据。
- 保持浅绿／深灰双主题、控件排列与设置行对齐、下拉选中勾号、键盘操作、上下展开、200／150ms reveal 动画，以及运行状态、开关状态与展开状态分离；左栏「运行队列」与「任务进度」标题行不显示右上角计数小数字，操作栏统一放于卡片底部分隔线下方。
- 业务字段变化沿用模板结构；只有用户明确要求调整通用视觉或交互规范时，才同步更新离线标准模板、`docs/ui/settings-ui-standard.md`、`docs/ui/task-ui-prompt.md` 和相关测试。
- 正式任务页内所有任务卡片的普通设置行、底部“实验性设置”子菜单、实验项行、`.task-debug-badge` 徽标与 `.task-experiment-active` 生效提示，
  必须使用统一的结构与样式类并命中 `pickup-task-settings.css` 模板规则：
  - 禁止在不同任务间混用旧版折叠结构或旧标签类（如已清理的 `.auto-experimental-tag`）；
  - 禁止因遗漏选择器而落入 `styles.css`（如 `form label` 的 `0.78rem` 加粗）或 `workbench.css` 的旧字号／加粗／小开关样式；
  - 不得以单元素 ID 补丁掩盖通用规则缺失。

## 实验性设置子菜单与显隐
- 每个任务及每个坐标资源的实验性设置统一放在对应设置／编辑区最底部的独立“实验性设置”折叠子菜单：
  - 任务页：位于各任务卡片内普通业务设置、中断与收尾设置之后、删除等操作按钮之前；
  - 坐标页：位于常规坐标与分类区配置之后、底部保存／复制／删除操作栏之前；
  - 不得散放在正常流程设置中，也不得放在“已保存任务”列表底部或任务卡片之外。
- 任务页与坐标页分别维护各自独立的浏览器“实验性模式”显示偏好（任务页位于“已保存任务”标题栏右侧，坐标页位于右侧“坐标编辑”标题栏右侧，互不联动）：
  - 右上角“实验性模式”开关默认关闭，关闭时连同标题一起隐藏整个底部“实验性设置”子菜单（设置 `hidden` 与 `inert`、不得获得键盘焦点），已保存的执行值与草稿保持不变；
  - 开启后才显示底部“实验性设置”折叠子菜单。
- 底部“实验性设置”子菜单默认收起，标题只负责展开与收起，不设置总开关；点开后展示各实验项的独立执行开关，
  且每个实验性选项必须明确注明为“实验性设置”（带“实验性设置”标识或说明），不与普通基线选项混淆。
- 展开状态、实验性模式显示偏好、任务运行状态与执行值分别维护，收起或隐藏不得重置配置。
- 已开启的实验项在子菜单收起、任务收起或右上角“实验性模式”关闭时，仍须能在卡片或标题区查看生效状态与改动标识。
  没有实验项的任务或坐标资源不渲染多余入口、不新增空菜单；同步维护离线模板与 UI 文档保持一致。

## UI 自动化校验（计算样式基准）
- 新增或修改任务／坐标 UI 控件（含实验项）时，定向 Playwright 测试除覆盖显隐、键盘焦点与数据隔离外，
  须校验关键计算样式，避免仅凭 DOM 存在通过测试而遗漏视觉偏差：
  - 任务面板基准：标题 `16px / 400`（`--text`）、说明 `14px / 400`（`--muted`）、徽标 `12px / 400`、开关 `56px × 32px`、卡片生效提示 `12px / 400`。
  - 坐标面板基准：保留 `13px` 密度与 `56px × 32px` 开关（右上角“实验性模式”胶囊开关 `42px × 24px`）。
- 本规范不改变根目录 `AGENTS.md` 的测试授权要求，不自动授权运行全量测试或代码检查。
