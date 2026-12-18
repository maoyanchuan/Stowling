import re
from pathlib import Path

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src" / "main" / "resources" / "stowling-web"


def read(name: str) -> str:
    return (WEB / name).read_text(encoding="utf-8")


def between(source: str, start: str, end: str) -> str:
    start_index = source.index(start)
    content_start = start_index + len(start)
    return source[content_start:source.index(end, content_start)]


def test_tasks_page_only_references_server_whitelisted_assets() -> None:
    html = read("tasks.html")
    server = (ROOT / "src/main/java/dev/stowling/v2/api/V2ControlServer.java").read_text(
        encoding="utf-8"
    )
    assets = set(re.findall(r'(?:href|src)="(/[^"?]+\.(?:css|js|png))"', html))
    assert assets
    for asset in sorted(assets):
        assert re.search(rf'Map\.entry\(\s*"{re.escape(asset)}"', server), (
            f"{asset} is not registered in V2ControlServer"
        )


def test_inventory_management_follows_tasks_in_navigation() -> None:
    common = read("common.js")
    navigation = between(common, "const NAV_ITEMS", "]);")
    assert "库存管理" in navigation
    assert navigation.index('page: "tasks"') < navigation.index('page: "storage"')
    assert (WEB / "storage.html").exists()
    assert (WEB / "storage.js").exists()


def test_narrow_rail_has_queue_above_logs_and_move_workbench_on_the_right() -> None:
    html = read("tasks.html")
    stage = between(
        html,
        '<section id="task-hero-stage"',
        'id="task-selection-area"',
    )
    assert stage.index('id="task-progress-meter"') < stage.index('id="task-queue-list"')
    assert stage.index('id="task-queue-list"') < stage.index('id="task-log-list"')
    assert html.index('id="task-hero-stage"') < html.index('id="task-selection-area"')
    assert 'id="hero-slim-run-bar"' in stage
    assert 'id="hero-config-view"' in stage
    assert 'id="hero-editor-host"' in stage
    assert "data-task-tab=" not in html
    assert "data-task-panel=" not in html
    assert 'class="rail-heading-title"' in stage
    assert 'class="rail-footer"' in stage
    assert 'id="task-queue-count"' not in stage
    assert 'id="task-log-count"' not in stage
    assert 'role="log"' in stage
    assert 'aria-live="off"' in stage
    assert 'tabindex="0"' in stage


def test_monitor_uses_shared_model_and_static_task_names() -> None:
    html = read("tasks.html")
    javascript = read("tasks.js")
    queue = between(javascript, "function renderQueue()", "function railAction")
    stop_flow = between(javascript, "function queueStopButton(entry)", "function renderQueue()")

    assert html.index('src="/task-monitor-model.js"') < html.index('src="/tasks.js"')
    assert "Monitor.queueEntries(" in queue
    assert "state.runs, state.queue, state.triggerStatuses" in queue
    assert 'Stowling.element("strong", "rail-task-name", entry.taskName)' in queue
    assert "rail-card-message" not in queue
    assert "selectTask" not in queue
    assert "selectTask" not in javascript
    assert "retryInterruption(entry.run)" in queue
    assert "skipInterruption(entry.run.runId)" in queue
    assert "queueStopButton(entry)" in queue
    assert "cancelRun(runId)" in stop_flow
    assert "forceStopRun(runId, { confirm: false })" in stop_flow
    assert "elements.queueList.scrollTop = scrollTop" in queue
    assert 'QUEUED: "排队中"' in javascript


def test_log_panel_has_summary_full_export_and_clear_buttons() -> None:
    html = read("tasks.html")
    monitor = between(html, 'id="hero-monitor-view"', 'id="hero-config-view"')
    panel = between(monitor, 'class="panel task-log-panel"', "</section>")
    assert 'id="task-log-title">实时运行日志</h2>' in panel
    assert 'id="task-progress-meter"' in monitor
    assert 'id="task-progress-label"' in monitor
    assert 'id="task-progress-value"' in monitor
    segments = between(monitor, 'id="task-progress-segments"', "</div>")
    assert segments.count("<i></i>") == 8
    assert monitor.index('id="task-progress-meter"') < monitor.index('id="task-log-list"')
    assert panel.count("<button ") == 3
    for button_id, label, hint in (
        ("export-task-logs", "导出日志", "导出主任务日志（含期间的自动进食）或最近扫描日志"),
        ("export-full-task-logs", "完整导出", "导出近期任务和 24 小时内的异常、卡死现场（重启后可导出，ZIP 最大 500 KB）"),
        ("clear-task-logs", "清空日志", "清空日志"),
    ):
        button = between(panel, f'<button id="{button_id}"', "</button>")
        assert f'aria-label="{label}"' in button
        assert 'title=' not in button
        after = panel.split(f'<button id="{button_id}"', 1)[1].split("</button>", 1)[1]
        assert re.match(r'\s*<span class="rail-log-hint"[^>]*>' + re.escape(hint) + r'</span>', after)
        assert "<svg " in button
    assert "<select " not in panel
    assert "<input " not in panel


@pytest.mark.parametrize("width", [1680, 390])
def test_log_hints_follow_mouse_only_even_when_disabled_or_refreshing(width: int) -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        try:
            browser = runtime.chromium.launch()
        except playwright.Error as error:
            pytest.skip(f"Playwright Chromium is required: {error}")
        page = browser.new_page(viewport={"width": width, "height": 990})
        page.set_content(re.sub(r"<script.*?</script>|<link[^>]+>", "", read("tasks.html"), flags=re.S))
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        buttons = page.locator(".rail-log-action")
        visible = page.locator(".rail-log-hint:visible")
        for disabled in (True, False):
            buttons.evaluate_all("(buttons,d) => buttons.forEach(b => b.disabled = d)", disabled)
            for i in range(3):
                button = buttons.nth(i)
                button.scroll_into_view_if_needed()
                bounds = button.bounding_box()
                panel = page.locator(".task-log-panel").bounding_box()
                assert bounds and panel
                for x, y in [(3, 4), (bounds["width"] / 2, bounds["height"] / 2)]:
                    page.mouse.move(bounds["x"] + x, bounds["y"] + y)
                    page.evaluate("document.querySelector('#task-log-list').replaceChildren('刷新')")
                    assert visible.count() == 1 and page.locator(".rail-log-hint").nth(i).is_visible()
                    hint = visible.bounding_box()
                    assert hint and panel["x"] <= hint["x"]
                    assert hint["x"] + hint["width"] <= panel["x"] + panel["width"]
                    assert hint["y"] + hint["height"] <= panel["y"] + panel["height"]
        page.mouse.move(1, 1)
        assert visible.count() == 0
        buttons.first.focus()
        page.keyboard.press("Tab")
        assert visible.count() == 0
        browser.close()


def test_log_icons_download_one_current_run_file_and_clear_the_buffer() -> None:
    javascript = read("tasks.js")
    export = between(javascript, "async function exportMonitorLogs(", "function downloadLog")
    clear = between(javascript, "async function clearMonitorLogs()", "async function exportMonitorLogs")
    render = between(javascript, "function renderMonitorLogs()", "async function clearMonitorLogs")
    assert "Monitor.createLogBuffer(300)" in javascript
    assert "taskLogs.ingest(state.runs, state.queue)" in javascript
    assert "ingestDiagnostics" not in javascript
    assert "/v1/task-diagnostics/since/" not in javascript
    assert 'elements.exportLogs.addEventListener("click", () => exportMonitorLogs())' in javascript
    assert "Monitor.logExportTarget(state)" in export
    assert "/v1/task-diagnostics/run/${encodeURIComponent(id)}" in export
    assert "Monitor.exportCurrentRun(batch, runId, run, mealLogs)" in export
    assert export.count("downloadLog(") == 1
    assert '"text/plain;charset=utf-8"' in export
    assert "URL.createObjectURL(blob)" in javascript
    assert "URL.revokeObjectURL(url)" in javascript
    assert 'elements.clearLogs.addEventListener("click", () => void clearMonitorLogs())' in javascript
    assert 'Stowling.request("/v1/task-runs", { method: "DELETE" })' in clear
    assert "window.StowlingScanDiagnostics.clear()" in clear
    assert "taskLogs.clear()" in clear
    assert "renderMonitorLogs()" in clear
    assert "taskLogs.entries().reverse()" in render
    assert "scrollTop <= 4" in render
    assert "elements.logList.scrollTop = 0" in render
    assert "innerHTML" not in javascript


def test_task_details_use_static_names_and_keep_interruption_recovery() -> None:
    html = read("tasks.html")
    javascript = read("tasks.js")
    runtime = between(javascript, "function runtimeCard(run)", "function renderQueue")

    stage = between(html, '<section id="task-hero-stage"', 'id="task-selection-area"')
    assert 'id="show-run-details"' in stage
    assert '<dialog id="task-run-details"' in html
    assert 'aria-labelledby="runtime-title"' in html
    assert "elements.runDetails.showModal()" in javascript
    assert "elements.runDetails.close()" in javascript
    assert 'state === "INTERRUPTION_FAILED"' in javascript
    assert "查看任务配置" not in javascript
    assert 'Stowling.element("strong", "", run.taskName)' in runtime
    assert '"选择任务"' not in runtime
    assert "retryInterruption(run)" in runtime
    assert "skipInterruption(run.runId)" in runtime
    assert "cancelRun(run.runId)" in runtime


def test_force_stop_is_available_for_active_runs_in_both_monitor_views() -> None:
    javascript = read("tasks.js")
    runtime = between(javascript, "function runtimeCard(run)", "function queueStateInfo")
    queue = between(javascript, "function renderQueue()", "function railAction")
    stop_flow = between(javascript, "function queueStopButton(entry)", "function renderQueue()")
    button = between(javascript, "function forceStopButton(runId)", "function listeningStateLabel")
    action = between(javascript, "async function forceStopRun(runId", "document.addEventListener")

    assert "if (isActiveRun(run)) {\n            actions.append(forceStopButton(run.runId))" in (
        runtime
    )
    assert "if (canManageRuntime() && entry.run) {\n                card.append(queueStopButton(entry))" in queue
    assert 'data-stop-stage' not in queue
    assert 'button.dataset.stopStage = armed ? "force" : "stop"' in stop_flow
    assert "forceStopRun(runId, { confirm: false })" in stop_flow
    assert 'railAction("强制停止", () => void forceStopRun(runId))' in button
    assert action.index("if (!confirmed) return;") < action.index("Stowling.request(")
    assert "/v1/task-runs/${encodeURIComponent(runId)}/force-stop" in action
    assert '{ method: "POST" }' in action
    assert "await loadRuns();" in action


def test_layout_keeps_a_scrollable_monitor_rail_and_responsive_columns() -> None:
    css = read("styles.css")
    console = between(css, ".task-console {", "}")
    rail = between(css, ".task-monitor-rail {", "}")
    assert "grid-template-columns: 300px minmax(0, 1fr)" in console
    assert "position: sticky" in rail
    assert "grid-template-rows: minmax(0, 1.1fr) minmax(0, 1fr)" in rail
    assert "overscroll-behavior: contain" in css
    assert "@media (max-width: 779px)" in css
    assert "@media (max-width: 520px)" in css


def test_monitor_and_move_resources_load_independently_then_connect_together() -> None:
    javascript = read("tasks.js")
    loading = between(
        javascript,
        "async function loadAll()",
        "function isActiveRun",
    )
    move_loading = between(
        javascript,
        "async function loadMoveResources()",
        "function renderMoveCoordinates()",
    )

    assert '"/v1/task-modules"' in loading
    assert '"/v1/task-runs"' in loading
    assert loading.count("Stowling.request(") == 2
    for removed in (
        '"/v1/tasks"',
        '"/v1/coordinates"',
        '"/v1/task-folders"',
        '"/v1/task-triggers"',
        "renderTaskList()",
        "renderRunControls()",
    ):
        assert removed not in loading
    assert '"/v1/tasks"' in move_loading
    assert '"/v1/coordinates"' in move_loading
    assert move_loading.count("Stowling.request(") == 2
    assert "if (state.moveDraft.id && !state.moveDirty)" in move_loading
    assert "state.moveDraft = Move.draftFromTask(refreshed);" in move_loading
    assert "syncMoveForm();" in move_loading
    assert "await Promise.all([loadAll(), loadMoveResources()]);" in javascript
    assert 'elements.refreshRuns.addEventListener("click", () => void loadRuns());' in (
        javascript
    )
    assert "updateRunActions" not in javascript


@pytest.mark.parametrize("theme", ["green", "gray"])
def test_task_progress_panel_matches_soft_utility_preview_computed_styles(theme: str) -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        last_error: Exception | None = None
        try:
            browser = runtime.chromium.launch()
        except Exception as error:
            last_error = error
            for channel in ("msedge", "chrome"):
                try:
                    browser = runtime.chromium.launch(channel=channel)
                    break
                except Exception as channel_error:
                    last_error = channel_error
        if browser is None:
            pytest.skip(f"Playwright Chromium is required: {last_error}")
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        page.emulate_media(reduced_motion="reduce")
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        html = re.sub(r"<link\b[^>]*>", "", html)
        page.set_content(html)
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        result = page.evaluate("""(theme) => {
            document.documentElement.dataset.theme = theme;
            document.getElementById("task-progress-label").textContent = "仓库物资拾取";
            document.getElementById("task-progress-value").textContent = "6 / 8";
            const segs = Array.from(document.querySelectorAll("#task-progress-segments i"));
            segs.forEach((seg, index) => seg.classList.toggle("is-filled", index < 6));
            const list = document.getElementById("task-log-list");
            const samples = [
                ["14:32:18", "仓库物资拾取 · 已取出第 6 个容器中的物资"],
                ["14:32:04", "仓库物资拾取 · 抵达北岸收集区"],
                ["14:31:52", "仓库物资拾取 · 开始仓库物资拾取"]
            ];
            list.replaceChildren(...samples.map(([ts, text]) => {
                const entry = document.createElement("article");
                entry.className = "rail-log-entry";
                const time = document.createElement("time");
                time.className = "rail-log-time";
                time.textContent = ts;
                const strong = document.createElement("strong");
                strong.textContent = text;
                entry.append(time, strong);
                return entry;
            }));
            const title = getComputedStyle(document.getElementById("task-log-title"));
            const row = getComputedStyle(document.querySelector(".rail-progress-row"));
            const meter = getComputedStyle(document.querySelector(".rail-meter"));
            const filledSeg = getComputedStyle(segs[0]);
            const emptySeg = getComputedStyle(segs[7]);
            const firstEntry = document.querySelector(".rail-log-entry");
            const firstTime = getComputedStyle(firstEntry.querySelector("time"));
            const firstStrong = getComputedStyle(firstEntry.querySelector("strong"));
            const firstDot = getComputedStyle(firstEntry, "::before");
            const secondDot = getComputedStyle(list.children[1], "::before");
            return {
                titleSize: title.fontSize,
                titleWeight: title.fontWeight,
                rowSize: row.fontSize,
                meterHeight: meter.height,
                meterGap: meter.gap,
                filledBg: filledSeg.backgroundColor,
                emptyBg: emptySeg.backgroundColor,
                timeSize: firstTime.fontSize,
                strongSize: firstStrong.fontSize,
                strongWeight: firstStrong.fontWeight,
                firstDotBg: firstDot.backgroundColor,
                secondDotBg: secondDot.backgroundColor,
            };
        }""", theme)
        meter = page.locator("#task-progress-segments")
        meter.evaluate("el => { el.dataset.state = 'flowing'; }")
        assert meter.evaluate("el => el.getAnimations({subtree: true}).length") == 0
        page.emulate_media(reduced_motion="no-preference")
        assert meter.evaluate("""el => el.getAnimations({subtree: true})
            .filter(a => a.animationName === 'task-progress-flow').length""") == 8
        meter.evaluate("el => { el.dataset.state = 'warning'; }")
        assert meter.evaluate("""el => el.getAnimations({subtree: true})
            .every(a => a.animationName !== 'task-progress-flow')""")
        browser.close()

    assert result["titleSize"] == "14px"
    assert result["titleWeight"] == "600"
    assert result["rowSize"] == "13px"
    assert result["meterHeight"] == "7px"
    assert result["meterGap"] == "4px"
    assert result["timeSize"] == "12px"
    assert result["strongSize"] == "14px"
    assert result["strongWeight"] == "600"
    if theme == "green":
        assert result["filledBg"] == "rgb(96, 132, 116)"
        assert result["emptyBg"] == "rgb(226, 231, 223)"
        assert result["firstDotBg"] == "rgb(45, 91, 99)"
        assert result["secondDotBg"] == "rgb(181, 194, 181)"
    else:
        assert result["filledBg"] == "rgb(154, 160, 172)"
        assert result["emptyBg"] == "rgb(46, 49, 56)"
        assert result["firstDotBg"] == "rgb(198, 202, 210)"
        assert result["secondDotBg"] == "rgb(80, 84, 94)"


def test_task_queue_panel_shrinks_independently_of_log_panel_height() -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        last_error: Exception | None = None
        try:
            browser = runtime.chromium.launch()
        except Exception as error:
            last_error = error
            for channel in ("msedge", "chrome"):
                try:
                    browser = runtime.chromium.launch(channel=channel)
                    break
                except Exception as channel_error:
                    last_error = channel_error
        if browser is None:
            pytest.skip(f"Playwright Chromium is required: {last_error}")
        page = browser.new_page(viewport={"width": 1440, "height": 900})
        page.emulate_media(reduced_motion="reduce")
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        html = re.sub(r"<link\b[^>]*>", "", html)
        page.set_content(html)
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        stage_script = read("tasks.js").split(
            "/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */",
            1,
        )[1]
        page.add_script_tag(content=stage_script)
        metrics = page.evaluate("""() => {
            document.documentElement.dataset.theme = "green";
            const stage = document.getElementById("task-hero-stage");
            const displayArea = document.getElementById("task-display-area");
            const logList = document.getElementById("task-log-list");
            const queueList = document.getElementById("task-queue-list");
            const logPanel = document.querySelector(".task-log-panel");

            // Fill log panel and queue panel with many items inside fixed-height hero stage.
            logList.replaceChildren(...Array.from({ length: 18 }, (_, idx) => {
                const entry = document.createElement("article");
                entry.className = "rail-log-entry";
                const time = document.createElement("time");
                time.className = "rail-log-time";
                time.textContent = `00:50:${String(idx).padStart(2, "0")}`;
                const strong = document.createElement("strong");
                strong.textContent = `日志条目 #${idx + 1} · 正在扫描容器与整理库存`;
                entry.append(time, strong);
                return entry;
            }));
            queueList.replaceChildren(...Array.from({ length: 12 }, (_, idx) => {
                const card = document.createElement("article");
                card.className = "rail-queue-card";
                const main = document.createElement("div");
                main.className = "rail-queue-main";
                const title = document.createElement("strong");
                title.className = "rail-task-name";
                title.textContent = `任务 #${idx + 1}`;
                const badge = document.createElement("span");
                badge.className = "rail-state";
                badge.textContent = idx === 0 ? "运行中" : "等待中";
                main.append(title, badge);
                card.append(main);
                return card;
            }));

            const monitorStageHeight = Math.round(stage.getBoundingClientRect().height);
            const monitorDisplayTop = Math.round(displayArea.getBoundingClientRect().top);
            const logWidth = Math.round(logPanel.getBoundingClientRect().width);
            const queueWidth = Math.round(queueList.getBoundingClientRect().width);
            const logScrolls = logList.scrollHeight > logList.clientHeight;
            const queueScrolls = queueList.scrollHeight > queueList.clientHeight;

            // Inject a sample saved task card and trigger config mode via task-stage-ui.
            const autoList = document.getElementById("auto-task-list");
            const card = document.createElement("article");
            card.className = "pickup-task-module";
            const header = document.createElement("div");
            header.className = "pickup-task-header";
            const toggle = document.createElement("button");
            toggle.type = "button";
            toggle.className = "pickup-task-toggle";
            toggle.setAttribute("aria-expanded", "false");
            toggle.textContent = "主仓库日常分类";
            const sw = document.createElement("input");
            sw.type = "checkbox";
            sw.className = "settings-switch";
            sw.checked = true;
            header.append(toggle, sw);
            const body = document.createElement("div");
            body.className = "pickup-task-body";
            body.hidden = true;
            body.style.height = "920px";
            body.textContent = "高内容表单测试";
            card.append(header, body);
            autoList.replaceChildren(card);

            // Simulate editor disclose open event
            toggle.setAttribute("aria-expanded", "true");
            body.hidden = false;
            document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                detail: { source: "auto-classify", button: toggle, body, open: true, name: "主仓库日常分类" }
            }));

            const configStageHeight = Math.round(stage.getBoundingClientRect().height);
            const configOverflowY = getComputedStyle(document.getElementById("hero-body")).overflowY;
            const mode = stage.dataset.mode;
            const editorHosted = document.getElementById("hero-editor-host").contains(body);
            const cardHighlighted = card.classList.contains("is-stage-editing");
            const slimBarVisible = !document.getElementById("hero-slim-run-bar").hidden;
            const runningBannerText = document.getElementById("hero-status-banner").textContent || "";

            // Simulate saving while running -> "下次任务生效" banner & card badge
            card.dataset.taskId = "cls-1";
            document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                detail: { source: "auto-classify", button: toggle, body, open: true, name: "主仓库日常分类" }
            }));
            document.dispatchEvent(new CustomEvent("stowling:task-saved", {
                detail: { path: "/v1/auto-classify-tasks/cls-1", method: "PUT" }
            }));
            const pendingBannerText = document.getElementById("hero-status-banner").textContent || "";
            const nextRunHint = document.getElementById("hero-autosave-hint").textContent || "";

            return {
                monitorStageHeight,
                configStageHeight,
                configOverflowY,
                logWidth,
                queueWidth,
                logScrolls,
                queueScrolls,
                mode,
                editorHosted,
                cardHighlighted,
                slimBarVisible,
                runningBannerText,
                pendingBannerText,
                nextRunHint,
            };
        }""")
        browser.close()

    assert metrics["monitorStageHeight"] == 610
    assert metrics["configStageHeight"] > 610
    assert metrics["configOverflowY"] == "visible"
    assert metrics["logWidth"] > metrics["queueWidth"] * 2
    assert metrics["logScrolls"] is True
    assert metrics["queueScrolls"] is True
    assert metrics["mode"] == "config"
    assert metrics["editorHosted"] is True
    assert metrics["cardHighlighted"] is True
    assert metrics["slimBarVisible"] is True
    assert "运行中可编辑" in metrics["runningBannerText"]
    assert "下次任务生效" in metrics["pendingBannerText"]
    assert "下次任务生效" in metrics["nextRunHint"]


@pytest.mark.parametrize("theme", ["green", "gray"])
def test_move_task_uses_simple_single_card_with_inline_recent_records(theme: str) -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        for channel in (None, "msedge", "chrome"):
            try:
                browser = runtime.chromium.launch(**({"channel": channel} if channel else {}))
                break
            except playwright.Error:
                continue
        if browser is None:
            pytest.skip("Playwright Chromium is required")
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        stage_script = read("tasks.js").split(
            "/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */", 1
        )[1]
        page.add_script_tag(content=stage_script)
        result = page.evaluate("""(theme) => {
            document.documentElement.dataset.theme = theme;
            const draft = document.getElementById("move-task-draft");
            const toggle = document.getElementById("toggle-move-draft");
            const body = document.getElementById("move-draft-body");
            const form = document.getElementById("move-task-form");
            draft.hidden = false;
            body.hidden = false;
            form.hidden = false;
            document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                detail: { source: "move", button: toggle, body, open: true, name: "移动到坐标" }
            }));
            const layout = document.getElementById("move-simple-layout");
            const recent = document.getElementById("move-recent-records");
            const otherRecent = document.getElementById("hero-other-recent");
            return {
                layoutVisible: Boolean(layout && layout.getBoundingClientRect().height > 0),
                recentVisible: Boolean(recent && recent.getBoundingClientRect().width > 200),
                otherRecentHidden: Boolean(otherRecent && otherRecent.hidden),
                pillText: document.getElementById("move-stage-pill")?.textContent?.trim() || "",
                noOverflow: document.documentElement.scrollWidth <= window.innerWidth,
            };
        }""", theme)
        browser.close()
    assert result == {
        "layoutVisible": True,
        "recentVisible": True,
        "otherRecentHidden": True,
        "pillText": "单步任务",
        "noOverflow": True,
    }


def test_stashed_draft_persists_as_card_and_repeated_poll_keeps_scroll() -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        for channel in (None, "msedge", "chrome"):
            try:
                browser = runtime.chromium.launch(**({"channel": channel} if channel else {}))
                break
            except playwright.Error:
                continue
        if browser is None:
            pytest.skip("Playwright Chromium is required")
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        page.add_script_tag(content=read("task-autosave.js"))
        stage_script = read("tasks.js").split(
            "/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */", 1
        )[1]
        page.add_script_tag(content=stage_script)
        result = page.evaluate("""() => {
            // 1. Stash a draft and verify card + filter pill appear
            const draftId = window.StowlingTaskDrafts.newId("pickup");
            window.StowlingTaskDrafts.save({
                id: draftId,
                type: "pickup",
                name: "草稿 · 新建掉落物拾取",
                kindLabel: "掉落物拾取",
                missingText: "请选择缓存位置",
                data: {coordinateId: "p1"}
            });
            const draftCard = document.querySelector('#task-draft-cards article.is-draft-card');
            const filterPill = document.getElementById("task-filter-draft");
            const filterVisible = Boolean(filterPill && !filterPill.hidden);
            const filterText = filterPill?.textContent?.trim() || "";

            // 2. Repeated disclose of the same open task does not reset scrollTop
            const heroBody = document.getElementById("hero-body");
            const draft = document.getElementById("move-task-draft");
            const toggle = document.getElementById("toggle-move-draft");
            const body = document.getElementById("move-draft-body");
            draft.hidden = false;
            body.hidden = false;
            body.style.height = "1200px";
            heroBody.style.maxHeight = "300px";
            heroBody.style.overflowY = "auto";
            document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                detail: { source: "move", button: toggle, body, open: true, name: "移动到坐标", draftId }
            }));
            heroBody.scrollTop = 180;
            // Simulate 2-second poll re-dispatching disclose for the same task
            document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                detail: { source: "move", button: toggle, body, open: true, name: "移动到坐标", draftId }
            }));
            const scrollAfterPoll = heroBody.scrollTop;
            const draftBanner = document.getElementById("hero-status-banner").textContent || "";

            // 3. Discarding draft clears card & storage
            window.StowlingTaskDrafts.discard(draftId);
            const remaining = window.StowlingTaskDrafts.list().length;
            return {
                hasDraftCard: Boolean(draftCard),
                filterVisible,
                filterText,
                scrollAfterPoll,
                draftBannerHasStashed: draftBanner.includes("草稿已暂存"),
                remaining,
            };
        }""")
        browser.close()
    assert result == {
        "hasDraftCard": True,
        "filterVisible": True,
        "filterText": "草稿 (1)",
        "scrollAfterPoll": 180,
        "draftBannerHasStashed": True,
        "remaining": 0,
    }


@pytest.mark.parametrize("theme", ["light", "green", "dark"])
def test_craft_restock_eight_step_flow_layout_and_navigation(theme: str) -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        for channel in (None, "msedge", "chrome"):
            try:
                browser = runtime.chromium.launch(**({"channel": channel} if channel else {}))
                break
            except playwright.Error:
                continue
        if browser is None:
            pytest.skip("Playwright Chromium is required")
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        page.add_script_tag(content=read("task-autosave.js"))
        stage_script = read("tasks.js").split(
            "/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */", 1
        )[1]
        page.add_script_tag(content=stage_script)
        result = page.evaluate("""(theme) => {
            if (theme === "dark") document.documentElement.removeAttribute("data-theme");
            else document.documentElement.setAttribute("data-theme", theme);
            const editor = document.getElementById("craft-restock-editor");
            const toggle = document.getElementById("toggle-craft-restock-draft");
            const body = document.getElementById("craft-restock-draft-body");
            const section = document.getElementById("craft-restock-flow-section");
            editor.hidden = false;
            body.hidden = false;
            editor.querySelector("fieldset").disabled = false;
            document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                detail: { source: "craft-restock", button: toggle, body, open: true, name: "自动合成补货" }
            }));
            const flow = window.StowlingTaskFlow.create(section, { initialStep: "targets" });
            flow.render([
                { key: "targets", idx: "01", name: "补货目标", row: 1, state: "active", tag: "必选", tagClass: "is-req", val: "建材区" },
                { key: "sources", idx: "02", name: "原料来源", row: 1, state: "active", tag: "必选", tagClass: "is-req", val: "2 个来源" },
                { key: "work", idx: "03", name: "工作工位", row: 1, state: "active", tag: "必选", tagClass: "is-req", val: "合成工坊" },
                { key: "strategy", idx: "04", name: "策略与上限", row: 1, state: "active", tag: "生效", tagClass: "is-req", val: "单3/总9盒" },
                { key: "emptyBox", idx: "05", name: "打包空盒", row: 2, state: "active", tag: "必选", tagClass: "is-req", val: "空盒区" },
                { key: "overflow", idx: "06", name: "超产溢出", row: 2, optional: true, dashedIncoming: true, state: "skip", tag: "跳过", tagClass: "is-skip", val: "未启用" },
                { key: "schedule", idx: "07", name: "定时触发", row: 2, optional: true, dashedIncoming: true, state: "skip", tag: "默认", tagClass: "is-skip", val: "仅手动" },
                { key: "cleanup", idx: "08", name: "中断收尾", row: 2, optional: true, dashedIncoming: true, state: "skip", tag: "默认", tagClass: "is-skip", val: "阶段中断" }
            ]);
            const nodes = Array.from(section.querySelectorAll(".classify-flow-node"));
            const rows = section.querySelectorAll(".classify-flow-grid").length;
            const recent = document.getElementById("craft-restock-recent-records");
            const otherRecent = document.getElementById("hero-other-recent");
            // Click step 06 and verify active panel switches
            section.querySelector('[data-flow-step="overflow"]').click();
            const overflowVisible = !section.querySelector('[data-flow-panel="overflow"]').hidden;
            const targetsHidden = section.querySelector('[data-flow-panel="targets"]').hidden;
            return {
                nodeCount: nodes.length,
                rowCount: rows,
                recentVisible: Boolean(recent && recent.getBoundingClientRect().width > 200),
                otherRecentHidden: Boolean(otherRecent && otherRecent.hidden),
                overflowVisible,
                targetsHidden,
                noOverflow: document.documentElement.scrollWidth <= window.innerWidth,
            };
        }""", theme)
        browser.close()
    assert result == {
        "nodeCount": 8,
        "rowCount": 2,
        "recentVisible": True,
        "otherRecentHidden": True,
        "overflowVisible": True,
        "targetsHidden": True,
        "noOverflow": True,
    }


@pytest.mark.parametrize("theme", ["light", "green", "dark"])
def test_material_collection_six_step_flow_layout_and_navigation(theme: str) -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        for channel in (None, "msedge", "chrome"):
            try:
                browser = runtime.chromium.launch(**({"channel": channel} if channel else {}))
                break
            except playwright.Error:
                continue
        if browser is None:
            pytest.skip("Playwright Chromium is required")
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        page.add_script_tag(content=read("task-autosave.js"))
        stage_script = read("tasks.js").split(
            "/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */", 1
        )[1]
        page.add_script_tag(content=stage_script)
        result = page.evaluate("""(theme) => {
            if (theme === "dark") document.documentElement.removeAttribute("data-theme");
            else document.documentElement.setAttribute("data-theme", theme);
            const editor = document.getElementById("material-editor");
            const toggle = document.getElementById("toggle-material-draft");
            const body = document.getElementById("material-draft-body");
            const section = document.getElementById("material-flow-section");
            editor.hidden = false;
            body.hidden = false;
            editor.querySelector("fieldset").disabled = false;
            document.dispatchEvent(new CustomEvent("stowling:task-disclose", {
                detail: { source: "material", button: toggle, body, open: true, name: "自动收集材料" }
            }));
            const flow = window.StowlingTaskFlow.create(section, { initialStep: "materials" });
            flow.render([
                { key: "materials", idx: "01", name: "材料清单", row: 1, state: "active", tag: "必选", tagClass: "is-req", val: "12 种材料" },
                { key: "filter", idx: "02", name: "投影过滤", row: 1, optional: true, dashedIncoming: true, state: "skip", tag: "默认", tagClass: "is-skip", val: "默认跳过潜影盒" },
                { key: "source", idx: "03", name: "取货来源", row: 1, state: "active", tag: "必选", tagClass: "is-req", val: "主分类区" },
                { key: "delivery", idx: "04", name: "交付位置", row: 2, state: "active", tag: "必选", tagClass: "is-req", val: "自动收材料" },
                { key: "boxed", idx: "05", name: "潜影盒交付", row: 2, optional: true, dashedIncoming: true, state: "skip", tag: "散装", tagClass: "is-skip", val: "散装交付" },
                { key: "cleanup", idx: "06", name: "中断收尾", row: 2, optional: true, dashedIncoming: true, state: "skip", tag: "默认", tagClass: "is-skip", val: "阶段中断" }
            ]);
            const nodes = Array.from(section.querySelectorAll(".classify-flow-node"));
            const rows = section.querySelectorAll(".classify-flow-grid.task-flow-cols-3").length;
            const recent = document.getElementById("material-recent-records");
            const otherRecent = document.getElementById("hero-other-recent");
            section.querySelector('[data-flow-step="boxed"]').click();
            const boxedVisible = !section.querySelector('[data-flow-panel="boxed"]').hidden;
            const materialsHidden = section.querySelector('[data-flow-panel="materials"]').hidden;
            return {
                nodeCount: nodes.length,
                rowCount: rows,
                recentVisible: Boolean(recent && recent.getBoundingClientRect().width > 200),
                otherRecentHidden: Boolean(otherRecent && otherRecent.hidden),
                boxedVisible,
                materialsHidden,
                noOverflow: document.documentElement.scrollWidth <= window.innerWidth,
            };
        }""", theme)
        browser.close()
    assert result == {
        "nodeCount": 6,
        "rowCount": 2,
        "recentVisible": True,
        "otherRecentHidden": True,
        "boxedVisible": True,
        "materialsHidden": True,
        "noOverflow": True,
    }


@pytest.mark.parametrize("theme", ["green", "dark"])
def test_saved_cards_stay_equal_height_and_anomalies_pin_inside_log_panel(theme: str) -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        for channel in (None, "msedge", "chrome"):
            try:
                browser = runtime.chromium.launch(**({"channel": channel} if channel else {}))
                break
            except playwright.Error:
                continue
        if browser is None:
            pytest.skip("Playwright Chromium is required")
        page = browser.new_page(viewport={"width": 1440, "height": 900})
        page.emulate_media(reduced_motion="reduce")
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        stage_script = read("tasks.js").split(
            "/* === Scheme D4: Unified Fixed-Height Hero Stage Controller === */", 1
        )[1]
        page.add_script_tag(content=stage_script)
        result = page.evaluate("""async (theme) => {
            if (theme === "dark") document.documentElement.removeAttribute("data-theme");
            else document.documentElement.setAttribute("data-theme", theme);

            function makeCard(listId, taskId, name, extra) {
                const card = document.createElement("article");
                card.className = "pickup-task-module";
                card.dataset.taskId = taskId;
                const header = document.createElement("div");
                header.className = "pickup-task-header";
                const title = document.createElement("h3");
                title.className = "pickup-task-title";
                const span = document.createElement("span");
                span.textContent = name;
                title.append(span);
                const btn = document.createElement("button");
                btn.type = "button";
                btn.className = "pickup-task-expand";
                const sw = document.createElement("input");
                sw.type = "checkbox";
                sw.className = "settings-switch";
                header.append(title, btn, sw);
                const body = document.createElement("div");
                body.className = "pickup-task-body";
                body.hidden = true;
                card.append(header);
                if (extra) extra(card);
                card.append(body);
                document.getElementById(listId).append(card);
                return card;
            }

            const c1 = makeCard("organize-zones-list", "org-1", "整理分类区");
            const c2 = makeCard("refresh-cache-list", "ref-1", "刷新缓存");
            const c3 = makeCard("craft-restock-list", "craft-1", "自动合成补货", (card) => {
                const res = document.createElement("div");
                res.className = "move-task-result craft-restock-result";
                res.dataset.tone = "warning";
                const summary = document.createElement("span");
                summary.className = "craft-restock-result-summary";
                summary.textContent = "请求 288，实际确认 0";
                const badge = document.createElement("span");
                badge.className = "craft-restock-result-badge";
                badge.textContent = "缺料 284 项";
                res.append(summary, badge);
                card.append(res);
            });

            window.StowlingCraftRestockDetails = {
                hasDetails: (id) => id === "craft-1",
                render: (id, host) => {
                    const p = document.createElement("p");
                    p.className = "mock-detail-content";
                    p.textContent = "缺橡木原木 64 组";
                    host.replaceChildren(p);
                    return true;
                }
            };

            // Trigger sync and wait for microtask flush
            document.dispatchEvent(new CustomEvent("stowling:craft-restock-results-updated"));
            await Promise.resolve();
            await Promise.resolve();

            const h1 = Math.round(c1.getBoundingClientRect().height);
            const h2 = Math.round(c2.getBoundingClientRect().height);
            const h3 = Math.round(c3.getBoundingClientRect().height);

            const pinned = document.getElementById("task-log-pinned");
            const pinnedVisibleBefore = !pinned.hidden;
            const pinnedText = pinned.textContent || "";
            const cardHintText = c3.querySelector(".task-card-d4-hint")?.textContent || "";

            // Expand details inside pinned card
            pinned.querySelector(".log-pin-btn")?.click();
            const detailRendered = Boolean(pinned.querySelector(".mock-detail-content"));

            // Dismiss issue -> pinned card hides cleanly
            pinned.querySelector(".log-pin-dismiss")?.click();
            const pinnedHiddenAfterDismiss = pinned.hidden;

            // Dispatch a FAILED run on another task -> pins as error card
            document.dispatchEvent(new CustomEvent("stowling:task-runs-updated", {
                detail: {
                    runs: [{ runId: "r-fail", taskId: "org-1", state: "FAILED", message: "目标容器区不可达", updatedAt: "2026-12-18T04:30:00Z" }],
                    queue: [],
                    triggers: []
                }
            }));
            await Promise.resolve();
            await Promise.resolve();
            const errorPinned = !pinned.hidden && (pinned.textContent || "").includes("目标容器区不可达");
            const orgErrorHint = c1.querySelector(".task-card-d4-hint")?.textContent || "";

            return {
                heightsEqual: h1 === h2 && h2 === h3,
                h1, h3,
                pinnedVisibleBefore,
                hasShortageText: pinnedText.includes("缺料 284 项") && pinnedText.includes("请求 288，实际确认 0"),
                cardHintText,
                detailRendered,
                pinnedHiddenAfterDismiss,
                errorPinned,
                orgErrorHint
            };
        }""", theme)
        browser.close()
    assert result["heightsEqual"] is True
    assert result["pinnedVisibleBefore"] is True
    assert result["hasShortageText"] is True
    assert result["cardHintText"] == "查看置顶 ↑"
    assert result["detailRendered"] is True
    assert result["pinnedHiddenAfterDismiss"] is True
    assert result["errorPinned"] is True
    assert result["orgErrorHint"] == "查看置顶 ↑"
