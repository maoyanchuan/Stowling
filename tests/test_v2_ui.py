from pathlib import Path
import shutil
import subprocess

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src" / "main" / "resources" / "stowling-web"


def read(name: str) -> str:
    return (WEB / name).read_text(encoding="utf-8")


def between(source: str, start: str, end: str) -> str:
    start_index = source.index(start)
    content_start = start_index + len(start)
    return source[content_start:source.index(end, content_start)]


def test_configuration_notice_appears_inside_the_connected_console() -> None:
    common = read("common.js")
    connection = between(common, "async function connectConsole()", "function onConnected(")

    assert connection.index('await request("/v1/status")') < connection.index(
        "renderConfigurationStatus(status)"
    )
    assert 'const nav = workspace.querySelector("#app-nav")' in common
    assert "workspace.prepend(panel)" in common
    assert "configurationNotice" in common
    assert "if (!configurationUnavailable)" in connection
    assert "Authorization" not in common
    assert "stowling-api.token" not in common
    assert "sessionStorage" not in common
    assert 'id="app-nav"' in read("index.html")
    assert 'id="connection-shell"' in read("index.html")
    assert 'id="auth-shell"' not in read("index.html")


def test_coordinate_editor_exposes_template_point_fields_and_optional_values() -> None:
    html = read("coordinates.html")
    for field in ("coordinate-name", "coordinate-x", "coordinate-y", "coordinate-z",
                  "coordinate-radius"):
        assert f'id="{field}"' in html
    assert 'src="/coordinate-editor.js"' in html
    assert 'src="/coordinates.js"' not in html
    assert 'id="connection-shell"' in html
    assert 'id="auth-shell"' not in html


def test_region_editor_accepts_two_three_dimensional_corners() -> None:
    html = read("coordinates.html")
    for corner in ("first", "second"):
        for axis in ("x", "y", "z"):
            assert f'id="region-{corner}-{axis}"' in html
    assert "...area(value.region)" in read("coordinate-editor-model.js")


def test_coordinate_inputs_hide_spinners_and_expand_pasted_triples() -> None:
    common = read("common.js")
    coordinates = read("coordinates.js")
    category_zones = read("category-zones.js")
    styles = read("styles.css")

    assert "function parseCoordinateTriple(value)" in common
    assert "function bindCoordinateInputs(...inputs)" in common
    assert "matches.length !== 3" in common
    assert "event.preventDefault()" in common
    assert 'input[type="number"]::-webkit-inner-spin-button' in styles
    assert "appearance: textfield" in styles
    assert "Stowling.bindCoordinateInputs(x, y, z)" in coordinates
    assert (
        "Stowling.bindCoordinateInputs(\n"
        "        elements.regionFirstX,\n"
        "        elements.regionFirstY,\n"
        "        elements.regionFirstZ\n"
        "    );"
    ) in coordinates
    assert "Stowling.bindCoordinateInputs(x, y, z)" in category_zones


def test_coordinate_page_uses_approved_dual_column_editor() -> None:
    html = read("coordinates.html")
    assert 'class="coordinate-shell"' in html
    assert 'class="coordinate-column coordinate-library"' in html
    assert 'class="coordinate-column coordinate-editor"' in html
    assert html.count('id="coordinate-form"') == 1
    assert 'id="coordinate-kind-picker"' in html
    assert 'class="resource-create-grid"' not in html


def test_coordinate_cards_collapse_to_the_saved_name() -> None:
    javascript = read("coordinates.js")
    styles = read("styles.css")

    assert 'Stowling.element(\n            "details"' in javascript
    assert 'Stowling.element(\n            "summary"' in javascript
    assert ".coordinate-point-editor[open]" in styles
    assert ".coordinate-point-summary" in styles


def test_task_model_preserves_recursive_steps_and_string_parameters() -> None:
    model = read("v2-task-model.js")
    editor = read("v2-task-editor.js")

    assert "function normalizeStep(value)" in model
    assert "normalizeStepList(value?.steps)" in model
    assert "normalizeStepList(value?.otherwise)" in model
    assert "parameters: normalizeParameters(step?.parameters)" in model
    assert "steps: Array.isArray(step?.steps)" in model
    assert "otherwise: Array.isArray(step?.otherwise)" in model
    assert "parameters[key] = String(entry)" in model
    assert "parameters.maxIterations = String(DEFAULT_REPEAT_ITERATIONS)" in model
    assert "maxIterations: String(DEFAULT_REPEAT_ITERATIONS)" in model
    assert 'resetCacheHasMore: "true"' in model
    assert "step.parameters[key] = String(value)" in editor
    assert 'step.parameters.negate = "true"' in editor
    assert 'module.level === "BASIC"' in model
    assert "function renderStepList(" in editor
    assert "function branchEditor(" in editor
    assert "step[branchKey] = []" in editor


def test_task_templates_use_recursive_basic_actions() -> None:
    model = read("v2-task-model.js")

    for module_id in (
        "COLLECT_DROPPED_ITEMS",
        "SCAN_CONTAINERS_IN_REGION",
        "RESOLVE_CONTAINER_CATEGORIES",
        "SELECT_CONTAINER",
        "WITHDRAW_ITEMS",
        "SELECT_STORAGE_TARGET",
        "DEPOSIT_ITEMS_TO_CONTAINERS",
        "WITHDRAW_FOOD",
        "EAT_FOOD",
        "SCAN_CATEGORY_MARKERS",
        "SELECT_MARKER_CONTAINER",
        "READ_CONTAINER",
        "SAVE_CATEGORY_MARKER_CACHE",
        "ASSERT_NO_MANAGED_ITEMS",
        "ASSERT_PLAYER_INVENTORY_RESTORED",
        "SYNC_COLLECTED_INVENTORY",
    ):
        assert module_id in model
    assert "function collectTask(" in model
    assert "function sortTask(" in model
    assert "function eatTask(" in model
    assert "function markerTask(" in model
    assert "function interruptionTask(" in model
    assert "composedOf" not in model
    assert "PRESET" not in model
    assert "INTERNAL" not in model
    assert 'repeatStep("FOOD_BELOW_THRESHOLD"' in model
    assert 'repeatStep("HAS_MARKER_CONTAINERS"' in model
    assert 'depositToRegionSteps("", "managed")' in model
    collect = model.split("function collectTask(", 1)[1]
    collect = collect.split("function cacheTask(", 1)[0]
    assert "CREATE_TASK" not in collect


def test_sort_task_navigates_to_cache_inside_each_cache_iteration() -> None:
    model = read("v2-task-model.js")
    sort = model.split("function sortTask(", 1)[1].split("function eatTask(", 1)[0]

    assert (
        '''repeatStep("CACHE_HAS_MORE", [
                actionStep("MOVE_TO_COORDINATE", {
                    targetRef: "output:container"
                }),
                withdraw,
                deposit
            ])'''
    ) in sort
    assert (
        '''sortContainers,
            actionStep("ASSERT_NO_MANAGED_ITEMS", {})'''
    ) in sort
    cache_start = sort.index('repeatStep("CACHE_HAS_MORE"')
    assert sort.index(
        'actionStep("MOVE_TO_COORDINATE"',
        cache_start
    ) < sort.index("withdraw,", cache_start)


def test_task_editor_supports_recursive_conditions_loops_and_task_creation() -> None:
    editor = read("v2-task-editor.js")
    model = read("v2-task-model.js")

    assert '"ACTION", "IF", "REPEAT", "CREATE_TASK"' in model
    assert '"ALWAYS"' in model
    assert '"FOOD_BELOW_THRESHOLD"' in model
    assert '"HAS_CONTAINERS"' in model
    assert '"HAS_CARRIED_ITEMS"' in model
    assert '"HAS_MANAGED_ITEMS"' in model
    assert '"CACHE_HAS_MORE"' in model
    assert '"HAS_MARKER_CONTAINERS"' in model
    assert "function createStepCard(" in editor
    assert "function conditionSelect(" in editor
    assert "function createTaskPrioritySelect(" in editor
    assert 'branchEditor(context, step, "steps", "满足时", path)' in editor
    assert 'branchEditor(context, step, "otherwise", "否则", path)' in editor
    assert "新任务会独立按所选优先级入队" in editor


def test_task_references_are_unified_and_show_resource_types() -> None:
    model = read("v2-task-model.js")
    editor = read("v2-task-editor.js")

    for value in (
        "coordinate:",
        "region:",
        "category-zone:",
        "task:",
        "output:container",
        "output:storage",
        "output:marker",
    ):
        assert value in model
    assert "function coordinateRef(" in model
    assert "function regionRef(" in model
    assert "function categoryZoneRef(" in model
    assert "function taskRef(" in model
    assert "function referenceSelect(" in editor
    assert 'parameter.kind === "resource-reference"' in editor
    assert 'parameter.kind === "coordinate-point"' in editor
    assert 'parameter.kind === "coordinate-reference"' in editor
    assert 'parameter.kind === "region-point"' in editor
    assert 'parameter.kind === "region-reference"' in editor
    assert 'parameter.kind === "category-zone-reference"' in editor
    assert 'parameter.kind === "container-reference"' in editor
    assert 'select.append(new Option("请选择已保存资源或前序选择结果", ""))' in editor
    assert 'label: "坐标"' in editor or '"coordinate": "坐标"' in editor
    assert '"category-zone": "分类区"' in editor
    assert 'task: "任务"' in editor
    assert 'output: "前序步骤结果"' in editor
    assert "normalizeLegacyReference" in editor


def test_task_model_keeps_the_interruption_contract() -> None:
    model = read("v2-task-model.js")

    assert '"DEFAULT"' in model
    assert '"CUSTOM"' in model
    assert '"NONE"' in model
    assert 'interruptionMode: isDefault ? "NONE" : mode' in model
    assert 'interruptionTaskRef: mode === "CUSTOM"' in model
    assert "defaultInterruptionFlow" in model
    assert "requeueAfterInterruption" in model


def test_task_queue_creation_priority_and_interruption_run_states() -> None:
    model = read("v2-task-model.js")
    tasks = read("tasks.js")
    editor = read("v2-task-editor.js")

    assert "function priorityRank(" in model
    assert "Model.priorityLabel(" in tasks
    assert "MAX_ROOT_STEPS = 128" in model
    assert "MAX_STEP_DEPTH = 16" in model
    assert "MAX_TOTAL_STEPS = 512" in model
    assert "MAX_REPEAT_ITERATIONS = 1_000_000" in model
    assert "CREATE_TASK" in model
    assert '沿用目标任务优先级' in editor
    assert 'taskRef: ""' in model
    assert "未指定优先级时沿用目标任务配置" in editor
    assert "delete payload.parameters.priority" in model
    assert "delete step.parameters.priority" in editor
    assert 'INTERRUPTING: "正在中断"' in tasks
    assert 'INTERRUPTION_FAILED: "中断收尾失败，队列暂停"' in tasks
    assert "function runStateMessage(" in tasks
    assert "正在执行中断收尾，队列暂停" in tasks
    assert "请重试收尾，或确认导航停止" in tasks
    assert '"INTERRUPTING",\n            "INTERRUPTION_FAILED"' in tasks
    assert "重试收尾" in tasks
    assert "尝试跳过收尾" in tasks
    assert "/retry-interruption" in tasks
    assert "/skip-interruption" in tasks
    assert "任务管理物品已处理完毕" in tasks
    assert "后端才允许跳过中断收尾" in tasks
    assert "确认风险后跳过" not in tasks


def test_task_target_outputs_match_editor_contract() -> None:
    editor = read("v2-task-editor.js")

    outputs = editor.split("function outputTypesFor(", 1)[1]
    outputs = outputs.split("function resourceTypesFromParameter(", 1)[0]
    deposit = outputs.split("DEPOSIT_ITEMS_TO_CONTAINERS: [", 1)[1]
    deposit = deposit.split("],", 1)[0]
    assert 'output-container' in deposit
    assert 'output-storage' in deposit
    assert 'output-marker' in deposit
    assert 'READ_CONTAINER: ["output-marker"]' in outputs
    target_types = editor.split("function targetReferenceTypesFor(", 1)[1]
    target_types = target_types.split("function outputTypesFor(", 1)[0]
    assert 'moduleId === "MOVE_TO_COORDINATE"' in target_types
    assert 'return ["coordinate", ...OUTPUT_TYPES]' in target_types
    assert 'moduleId === "READ_CONTAINER"' in target_types
    assert 'return ["output-marker"]' in target_types
    assert (
        'return ["coordinate", "region", ...outputTypesFor(moduleId)];'
        in target_types
    )


def test_task_model_keeps_the_auto_eat_flow() -> None:
    model = read("v2-task-model.js")
    eat = model.split("function eatTask(", 1)[1]
    eat = eat.split("function markerTask(", 1)[0]

    assert 'const eatLoop = repeatStep(' in eat
    assert 'const gate = ifStep(' in eat
    assert '"FOOD_BELOW_THRESHOLD"' in eat
    assert 'actionStep("WITHDRAW_FOOD"' in eat
    assert 'actionStep("EAT_FOOD"' in eat
    assert "Model.eatTask(" not in read("tasks.js")


def test_coordinate_choices_only_show_the_saved_name() -> None:
    model = read("coordinate-model.js")

    assert 'return String(value?.name || "");' in model
    assert "value.x" not in model
    assert "value.y" not in model
    assert "value.z" not in model
    assert "rawRadius === null" in model


def test_task_page_supports_monitor_actions_and_fixed_move_launch() -> None:
    html = read("tasks.html")
    tasks = read("tasks.js")

    assert "刷新" in html
    assert "取消任务" in tasks
    assert "运行任务" not in html
    assert "运行任务" not in tasks
    assert "`/v1/tasks/${encodeURIComponent(state.moveDraft.id)}/runs`" in tasks
    assert 'Autosave.write(endpoint, "POST", payload)' in tasks
    assert "/v1/task-runs" in tasks
    assert "/v1/task-runs/${encodeURIComponent(runId)}/cancel" in tasks
    assert '"RUNNING",\n            "WAITING",' in tasks
    assert '"INTERRUPTING",\n            "INTERRUPTION_FAILED"' in tasks
    assert "isActiveRun(run)" in tasks
    assert 'run.state === "INTERRUPTION_FAILED"' in tasks
    failed_actions = between(
        tasks,
        'if (run.state === "INTERRUPTION_FAILED")',
        "else if (isActiveRun(run))",
    )
    assert "retryInterruption(run.runId)" in failed_actions
    assert "skipInterruption(run.runId)" in failed_actions
    assert "取消任务" not in failed_actions
    assert "run.completedSteps" in tasks
    assert "run.totalSteps" in tasks


def test_task_page_removes_generic_editor_but_keeps_fixed_move_launch() -> None:
    html = read("tasks.html")
    tasks = read("tasks.js")

    assert 'id="task-form"' not in html
    assert 'id="task-display-area"' in html
    assert 'id="task-run-panel"' not in html
    assert 'id="run-task-select"' not in html
    assert 'id="run-task-button"' not in html
    for removed in (
        "state.runTaskId",
        "renderRunControls",
        "updateRunActions",
        "function runTask(",
        "selectTask",
    ):
        assert removed not in tasks
    loading = between(tasks, "async function loadAll()", "function isActiveRun")
    assert loading.count("Stowling.request(") == 2
    assert '"/v1/task-modules"' in loading
    assert '"/v1/task-runs"' in loading


def test_trigger_model_survives_without_a_task_trigger_editor() -> None:
    html = read("tasks.html")
    model = read("v2-task-model.js")
    trigger_model = read("v2-trigger-model.js")
    tasks = read("tasks.js")

    assert (WEB / "v2-trigger-model.js").exists()
    assert '<script src="/v2-trigger-model.js" defer></script>' not in html
    assert 'id="task-trigger-settings"' not in html
    assert 'id="new-trigger-button"' not in html
    assert "watchTask" not in model
    assert "trigger: task.trigger" not in model
    assert "FOOD_LEVEL_AT_OR_BELOW" in trigger_model
    assert "DROPPED_ITEMS" in trigger_model
    assert "CACHE_UPDATED" in trigger_model
    assert "cacheRegionId" in trigger_model
    assert "payloadTrigger" in trigger_model
    assert "state.triggerStatuses" in tasks
    assert '"/v1/task-triggers"' not in tasks
    assert "renderTriggerEditor" not in tasks
    assert "/v1/task-triggers/${" not in tasks


def test_task_page_reserves_display_and_selection_workbench() -> None:
    styles = read("styles.css")
    workbench = between(styles, ".task-workbench {", "}")
    display = between(styles, ".task-display-placeholder {", "}")
    selection = between(styles, ".task-selection-panel {", "}")
    summary = between(styles, ".move-task-summary {", "}")

    assert 'body[data-page="tasks"] .workspace' in styles
    assert "grid-template-columns: minmax(0, 1fr)" in workbench
    assert "min-height: 10rem;" in display
    assert "min-height: 10rem;" in selection
    assert "display: flex;" in summary
    assert "min-height: 3.75rem;" in summary
    assert "margin-bottom: 0;" in between(
        styles,
        ".task-display-placeholder .panel-heading,",
        "}",
    )
    assert "grid-template-columns: 280px minmax(0, 1fr)" not in styles


def test_dashboard_has_an_independent_trigger_status_panel() -> None:
    html = read("index.html")
    dashboard = read("dashboard.js")

    assert 'id="dashboard-trigger-status"' in html
    assert "触发器状态" in html
    assert "renderTriggerStatuses" in dashboard
    assert "runs.triggers" in dashboard


def test_dashboard_uses_new_resource_endpoints_only() -> None:
    dashboard = read("dashboard.js")
    assert "/v1/status" in dashboard
    assert "/v1/coordinates" in dashboard
    assert "/v1/tasks" in dashboard
    assert "/v1/task-runs" in dashboard
    for old in ("/v1/config/", "/v1/pickup", "/v1/containers"):
        assert old not in dashboard


def test_dashboard_localizes_states_and_marks_stale_data() -> None:
    dashboard = read("dashboard.js")
    html = read("index.html")

    assert '["RUNNING", "运行中"]' in dashboard
    assert '["FAILED", "失败"]' in dashboard
    assert '"RUNNING", "已入队"' in dashboard
    assert "stateTagClass(trigger.state)" in dashboard
    assert 'return "danger";' in dashboard
    assert "同步失败，正在显示上次数据" in dashboard
    assert 'id="dashboard-summary"' in html
    assert 'class="status-grid dashboard-stats"' in html


def test_category_zone_page_uses_automatic_display_bindings() -> None:
    html = read("category-zones.html")
    javascript = read("category-zones.js")
    model = read("category-zone-model.js")

    assert "分类物识别区" in javascript
    assert "储存区" in javascript
    assert "摆放方块、展示框、展示架和花盆内物品" in javascript
    assert "忽略支撑方块" in javascript
    assert "容器例外规则" in javascript
    assert "追加允许物品" in javascript
    assert "替换自动分类" in javascript
    assert "markerFirstX" in model
    assert "storageSecondZ" in model
    assert "ignoredMarkerBlockIds" in model
    assert "containerOverrides" in model
    assert "normalizeContainerOverride" in model
    assert 'Stowling.request("/v1/category-zones")' in javascript
    assert 'Stowling.request("/v1/category-rules")' in javascript
    assert 'id="new-category-zone-form"' in html
    assert 'id="add-new-binding-button"' in html


def test_retained_pages_hide_internal_ids_and_removed_controls() -> None:
    pages = "\n".join(
        read(name)
        for name in ("coordinates.html", "tasks.html")
    )
    scripts = "\n".join(
        read(name)
        for name in (
            "coordinate-model.js",
            "coordinates.js",
            "v2-task-model.js",
            "v2-task-editor.js",
            "tasks.js",
        )
    )
    for removed in ("任务 ID", "步骤 ID"):
        assert removed not in pages
    assert "任务 ID" not in scripts
    assert "步骤 ID" not in scripts


def test_legacy_pickup_region_container_and_schedule_entries_are_gone() -> None:
    assert not (WEB / "coordinate-regions.js").exists()
    assert not (WEB / "task-resources.js").exists()
    assert not (WEB / "pickup.html").exists()
    assert not (WEB / "containers.html").exists()
    retained = "\n".join(
        path.read_text(encoding="utf-8")
        for path in sorted(WEB.glob("*"))
        if path.is_file()
    )
    for removed in (
        "/v1/config/",
        "/v1/task-definitions",
        "/v1/pickup",
        "/v1/containers",
        "PICKUP",
        "启用调度",
    ):
        assert removed not in retained


def test_pages_share_console_heading_with_contextual_subtitles() -> None:
    pages = (
        ("index.html", "状态概览"),
        ("coordinates.html", "坐标管理"),
        ("tasks.html", "任务管理"),
        ("backpack.html", "背包管理"),
        ("category-zones.html", "分类区管理"),
        ("storage.html", "库存管理"),
        ("accounts.html", "账号管理"),
    )
    for name, label in pages:
        html = read(name)
        sidebar = html.split('<aside id="app-sidebar"', 1)[1].split("</aside>", 1)[0]
        header = html.split('<header class="topbar">', 1)[1].split("</header>", 1)[0]
        assert "<strong>Stowling</strong><small>控制台</small>" in sidebar
        assert f"<h1>{label}</h1>" in header
        assert "<p>" in header
        assert f"<title>{label} · Stowling</title>" in html


def test_console_pages_use_the_packaged_brand_icon() -> None:
    for path in sorted(WEB.glob("*.html")):
        html = read(path.name)
        assert '<link rel="icon" type="image/png" href="/icon.png">' in html
        assert '<img class="brand-mark" src="/icon.png"' in html


def test_coordinate_navigation_uses_one_entry_and_preserves_old_resource_links() -> None:
    common = read("common.js")
    editor = read("coordinate-editor.js")
    nav = common.split("const NAV_ITEMS", 1)[1].split("]);", 1)[0]
    assert 'href: "/coordinates.html"' in nav
    assert 'href: "/category-zones.html"' not in nav
    assert 'window.addEventListener("hashchange", mountNavigation);' in common
    for anchor in ("#coordinate-points", "#regions", "#category-zones"):
        assert anchor in editor


def test_header_and_content_share_responsive_page_width() -> None:
    styles = read("styles.css")

    assert "--page-max-width: 1420px;" in styles
    assert "--page-gutter: 1rem;" in styles
    assert (
        ".topbar,\nmain {\n"
        "    width: min(var(--page-max-width), calc(100% - 2 * var(--page-gutter)));\n"
        "    margin: 0 auto;\n}"
    ) in styles
    assert (
        "@media (max-width: 760px) {\n"
        "    :root {\n"
        "        --page-gutter: 0.5rem;\n"
        "    }"
    ) in styles
    for page in ("dashboard", "coordinates", "tasks", "category-zones", "storage"):
        assert f'body[data-page="{page}"] main' not in styles
        assert f'main[data-page="{page}"]' not in styles


def test_coordinate_editors_group_xyz_and_separate_optional_settings() -> None:
    html = read("coordinates.html")
    assert 'id="point-options" class="editor-options"' in html
    assert 'class="coordinate-corner-fields"' in html
    assert 'id="coordinate-radius"' in html
    assert 'id="coordinate-dimension"' not in html
    assert 'id="library-footer"' in html


def test_coordinate_library_omits_controls_outside_the_template() -> None:
    html = read("coordinates.html")
    javascript = read("coordinate-editor.js")
    assert 'id="coordinate-search"' not in html
    assert "搜索资源" not in html
    assert "搜索名称或坐标" not in html
    assert "#coordinate-search" not in javascript
    assert "filterLibrary" not in javascript
    assert 'id="refresh-coordinates"' not in html
    assert "#refresh-coordinates" not in javascript
    assert "储存区成员" not in html


def test_category_bindings_collapse_ranges_and_keep_rules_on_demand() -> None:
    javascript = read("category-zones.js")

    assert 'Stowling.element("details", "category-binding-card")' in javascript
    assert "function appendBinding(" in javascript
    assert "Settings.bindDisclosure(card, summary, body, expanded)" in javascript
    assert "card.open = expanded" in javascript
    assert 'Settings.disclosure("识别规则与容器例外"' in javascript
    assert "ranges.append(marker.root, storage.root)" in javascript
    assert "settingsBody.append(recognition, overrideHeading, overrides, overrideActions)" in (
        javascript
    )
    assert "containerOverrides: overrideReaders.map((reader) => reader.read())" in javascript
    assert "bindingDescription(binding)" in javascript


def test_task_console_shows_monitor_beside_fixed_move_panels() -> None:
    html = read("tasks.html")
    rail = between(html, '<aside class="task-monitor-rail"', "</aside>")
    selection = between(
        html,
        'id="task-selection-area"',
        '<dialog id="task-run-details"',
    )

    assert 'class="task-console"' in html
    assert "data-task-tab=" not in html
    assert "data-task-panel=" not in html
    for marker in ("task-queue-list", "task-log-list", "export-task-logs"):
        assert marker in rail
    for marker in ("task-display-area", "task-list-title", "task-selection-panel"):
        assert marker in selection
    for removed in ("task-list-count", 'id="task-list"', "task-run-panel"):
        assert removed not in selection
    assert selection.index('id="task-display-area"') < selection.index(
        'class="panel task-selection-panel"'
    )
    assert 'id="task-run-details"' in html
    assert 'id="runtime-list"' in html


def test_legacy_trigger_route_is_gone_and_monitor_polling_stays_separate() -> None:
    javascript = read("tasks.js")
    html = read("tasks.html")

    assert "#triggers" not in javascript
    assert "hasLegacyTriggerHash" not in javascript
    assert "openTriggersAfterTaskReady" not in javascript
    assert "window.history.replaceState" not in javascript
    assert 'window.addEventListener("hashchange"' not in javascript
    assert "panel.hidden =" not in javascript
    assert "handleTaskTabKeydown" not in javascript
    assert "task-trigger-settings" not in html
    assert "selectTask" not in javascript
    assert "state.runTaskId" not in javascript

    polling = between(javascript, "async function loadRuns()", "function renderRuntime")
    assert "setTaskRoute(" not in polling
    assert "renderQueue()" in polling
    assert "appendMonitorLogs()" in polling
    assert "renderRuntime()" in polling
    assert "同步失败 · 显示上次状态" in polling
    assert "updateRunActions" not in polling


def test_task_page_has_no_task_filters_or_list_state() -> None:
    html = read("tasks.html")
    javascript = read("tasks.js")

    for value in ("ALL", "NORMAL", "INTERRUPTION"):
        assert f'data-task-filter="{value}"' not in html
    for removed in (
        "taskFilter",
        "isInterruptionTask",
        "matchesTaskFilter",
        "state.tasks",
        '"/v1/tasks"',
    ):
        assert removed not in javascript
    assert "defaultInterruptionFlow" not in javascript
    assert "interruptionTaskRef" not in javascript


def test_task_page_does_not_expose_creation_templates_or_modules() -> None:
    html = read("tasks.html")
    javascript = read("tasks.js")

    for removed in (
        '<details class="task-template-menu">',
        'id="task-module-panel"',
        'id="new-task-button"',
        'id="new-cache-task-button"',
        'id="new-sort-task-button"',
        'id="new-marker-task-button"',
        'id="new-interruption-task-button"',
        'id="new-auto-eat-task-button"',
    ):
        assert removed not in html
    for removed_function in (
        "function startNewTask(",
        "function startTaskTemplate(",
        "function createAutoEatPreset(",
        "function renderModuleCatalog(",
    ):
        assert removed_function not in javascript
    assert "选择一个任务开始" not in html


def test_shared_tabs_and_resource_partitions_hide_inactive_content() -> None:
    styles = read("styles.css")

    assert ".page-subnav {" in styles
    assert '.page-subnav-tab[aria-selected="true"]' in styles
    assert ".page-subnav-tab:focus-visible" in styles
    assert (
        ".page-tab-panel[hidden],\n"
        ".resource-tab-panel[hidden] {\n"
        "    display: none !important;\n"
        "}"
    ) in styles
    assert (
        ".resource-tab-panel {\n"
        "    display: grid;\n"
        "    grid-template-columns: minmax(0, 1fr);"
    ) in styles


def test_workflow_tree_styles_support_nested_details_and_mobile_indent() -> None:
    styles = read("styles.css")

    for selector in (
        ".workflow-tree",
        ".workflow-node-details",
        ".workflow-node-tools",
        ".workflow-node-summary",
        ".workflow-node-body",
        ".workflow-node-config",
        ".workflow-config-meta",
        ".workflow-action-editor",
        ".workflow-node-help",
        ".workflow-branch-heading",
        ".workflow-step-list",
        ".workflow-branch-empty",
        ".workflow-node-invalid",
        ".workflow-node-unsupported",
        ".workflow-depth-4",
    ):
        assert selector in styles
    assert ".workflow-node-summary:focus-visible" in styles
    assert (
        ".workflow-node-tools {\n"
        "    position: absolute;"
    ) in styles
    assert 'workflow-node[data-depth="4"]' in styles
    mobile = styles.split("@media (max-width: 600px) {", 1)[1]
    assert ".workflow-branch," in mobile
    assert "--workflow-branch-offset: 0;" in mobile


def test_monitor_initializes_without_a_default_task_or_run_controls() -> None:
    javascript = read("tasks.js")
    loading = between(javascript, "async function loadAll()", "function isActiveRun")
    polling = between(javascript, "async function loadRuns()", "function renderRuntime")

    assert loading.count("Stowling.request(") == 2
    assert '"/v1/task-modules"' in loading
    assert '"/v1/task-runs"' in loading
    assert '"/v1/tasks"' not in loading
    assert '"/v1/coordinates"' not in loading
    assert "await Promise.all([loadAll(), loadMoveResources()]);" in javascript
    assert 'elements.refreshRuns.addEventListener("click", () => void loadRuns());' in (
        javascript
    )
    assert "renderRuntime();" in polling
    assert "renderQueue();" in polling
    assert "appendMonitorLogs();" in polling
    assert "updateRunActions" not in javascript
    for removed in ("state.runTaskId", "renderRunControls", "state.tasks"):
        assert removed not in javascript
    assert "Model.priorityLabel(" in javascript


def test_lightweight_animations_respect_reduced_motion_and_hidden_content() -> None:
    styles = read("styles.css")

    assert "@keyframes ui-reveal" in styles
    assert "::details-content" in styles
    assert "@media (prefers-reduced-motion: reduce)" in styles
    assert "animation: none !important" in styles
    assert ".task-welcome[hidden]" in styles
    assert ".coordinate-point-editor[hidden]" in styles
    assert ".search-empty[hidden]" in styles


def test_console_auto_connects_without_token_and_retries_on_failure() -> None:
    node = shutil.which("node")
    if node is None:
        pytest.skip("Node.js is required")
    for page in ("index.html", "coordinates.html", "tasks.html", "backpack.html",
                 "storage.html", "category-zones.html"):
        html = read(page)
        assert 'id="connection-shell"' in html
        assert 'id="auth-shell"' not in html
    script = r"""
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");
const commonSource = fs.readFileSync(process.argv[1], "utf8");

function makeNode(tag, id = "") {
    const classes = new Set();
    const node = {
        tagName: tag,
        id,
        className: "",
        textContent: "",
        dataset: {},
        attributes: {},
        listeners: {},
        children: [],
        classList: {
            add(name) { classes.add(name); },
            remove(name) { classes.delete(name); },
            contains(name) { return classes.has(name); },
            toggle(name, force) {
                if (force) classes.add(name);
                else classes.delete(name);
            },
        },
        setAttribute(name, value) { this.attributes[name] = String(value); },
        addEventListener(type, handler) { this.listeners[type] = handler; },
        append(...items) { this.children.push(...items); },
        replaceChildren(...items) { this.children = [...items]; },
        querySelector(selector) {
            if (selector.startsWith("#")) {
                const target = selector.slice(1);
                for (const child of this.children) {
                    if (child.id === target) return child;
                    const found = child.querySelector?.(selector);
                    if (found) return found;
                }
            }
            return null;
        },
        remove() {},
        after() {},
    };
    return node;
}

async function runScenario(responses) {
    const shell = makeNode("div", "connection-shell");
    const workspace = makeNode("div", "workspace");
    workspace.setAttribute("aria-hidden", "true");
    const nav = makeNode("nav", "app-nav");
    const label = makeNode("span", "connection-label");
    const dot = makeNode("span", "connection-dot");
    const toast = makeNode("div", "toast-region");
    const nodes = new Map([
        ["#connection-shell", shell],
        ["#workspace", workspace],
        ["#app-nav", nav],
        ["#connection-label", label],
        ["#connection-dot", dot],
        ["#toast-region", toast],
    ]);
    const calls = [];
    const document = {
        documentElement: {dataset: {theme: "green"}},
        body: {dataset: {}, prepend() {}},
        createElement: (tag) => makeNode(tag),
        querySelector(selector) {
            if (nodes.has(selector)) return nodes.get(selector);
            return shell.querySelector(selector);
        },
    };
    const window = {
        addEventListener() {},
        setTimeout() { return 1; },
        clearTimeout() {},
    };
    const fetch = async (path, options) => {
        calls.push({path, headers: Object.fromEntries(options.headers.entries())});
        const next = responses.shift();
        if (next instanceof Error) throw next;
        return {
            ok: next.status >= 200 && next.status < 300,
            status: next.status,
            text: async () => JSON.stringify(next.body),
        };
    };
    const context = vm.createContext({
        window, document, fetch, Headers, AbortController, Event, Promise, Map, Set, Object, String, Error,
    });
    vm.runInContext(commonSource, context);
    let connectedRuns = 0;
    window.Stowling.onConnected(() => { connectedRuns += 1; });
    window.Stowling.mountPage("dashboard");
    await new Promise((resolve) => setImmediate(resolve));
    return {
        Stowling: window.Stowling,
        shell,
        workspace,
        label,
        calls,
        connectedRuns: () => connectedRuns,
    };
}

(async () => {
    const direct = await runScenario([{status: 200, body: {state: "IDLE"}}]);
    assert.equal(direct.calls.length, 1);
    assert.equal(direct.calls[0].path, "/v1/status");
    assert.equal(direct.calls[0].headers.authorization, undefined);
    assert.equal(direct.Stowling.isConnected(), true);
    assert.equal(direct.workspace.attributes["aria-hidden"], "false");
    assert.equal(direct.shell.classList.contains("connected"), true);
    assert.equal(direct.label.textContent, "已连接");
    assert.equal(direct.connectedRuns(), 1);

    const retry = await runScenario([
        new Error("offline"),
        {status: 200, body: {state: "IDLE"}},
    ]);
    assert.equal(retry.Stowling.isConnected(), false);
    assert.equal(retry.workspace.attributes["aria-hidden"], "true");
    assert.equal(retry.label.textContent, "未连接");
    const button = retry.shell.querySelector("#reconnect-button");
    assert.ok(button);
    button.listeners.click();
    await new Promise((resolve) => setImmediate(resolve));
    assert.equal(retry.Stowling.isConnected(), true);
    assert.equal(retry.workspace.attributes["aria-hidden"], "false");
    assert.equal(retry.shell.classList.contains("connected"), true);
    assert.equal(retry.connectedRuns(), 1);
})().catch((error) => {
    console.error(error);
    process.exit(1);
});
"""
    subprocess.run([node, "-e", script, str(WEB / "common.js")], check=True)

