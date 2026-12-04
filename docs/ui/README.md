# 任务与坐标标准模板

直接打开 [settings-standard.html](settings-standard.html)。
这是唯一标准模板入口。固定侧栏提供“任务／坐标”选项卡，手机通过页头菜单打开导航。
[视觉原稿](previews/settings-soft-utility-preview.html) 保存在 previews 目录，供比对。

两个面板在同一文档中，切换时保留已填写的内容和展开状态。
右上角的浅绿／深灰主题同时作用于两个选项卡；支持键盘切换，隐藏面板不能获得焦点。
旧的任务、坐标两个独立 HTML 已删除。

[公共标准](settings-ui-standard.md) 说明选项卡、主题、控件和状态边界。
[项目提示词](task-ui-prompt.md) 保留业务字段和交互约定。
模板资源集中在 `shared/`；在仓库中直接打开 HTML 即可离线预览。

标准模板与正式控制台页面均使用柔和工具风的浅绿（暖白+深青）和纯中性深灰（无绿色元素）配色，桌面固定侧栏可收起，正文独立滚动。
模板中的任务运行和资源保存只使用演示状态，不连接游戏；正式页复用 `src/main/resources/stowling-web/` 下的共享外壳与真实控制接口。

`tests/test_single_settings_template.py` 验证单入口、选项卡切换、两侧草稿保留、
统一主题、键盘与焦点管理。原任务和坐标模板回归也已迁移到此入口。
运行测试和视觉验证仍遵守 `AGENTS.md` 与用户授权。
