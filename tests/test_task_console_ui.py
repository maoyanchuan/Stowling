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


def test_inventory_management_follows_tasks_in_navigation() -> None:
    common = read("common.js")
    navigation = between(common, "const NAV_ITEMS", "]);")
    assert "库存管理" in navigation
    assert navigation.index('page: "tasks"') < navigation.index('page: "storage"')
    assert (WEB / "storage.html").exists()
    assert (WEB / "storage.js").exists()


def test_narrow_rail_has_queue_above_logs_and_move_workbench_on_the_right() -> None:
    html = read("tasks.html")
    rail = between(
        html,
        '<aside class="task-monitor-rail"',
        "</aside>",
    )
    assert rail.index('id="task-queue-list"') < rail.index('id="task-log-list"')
    assert html.index("</aside>") < html.index('id="task-selection-area"')
    assert "data-task-tab=" not in html
    assert "data-task-panel=" not in html
    assert 'class="rail-heading-title"' in rail
    assert 'class="rail-footer"' in rail
    assert 'id="task-queue-count"' not in rail
    assert 'id="task-log-count"' not in rail
    assert 'role="log"' in rail
    assert 'aria-live="off"' in rail
    assert 'tabindex="0"' in rail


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
    panel = between(html, 'class="panel task-log-panel"', "</section>")
    assert 'id="task-log-title">任务进度</h2>' in panel
    assert 'id="task-progress-meter"' in panel
    assert 'id="task-progress-label"' in panel
    assert 'id="task-progress-value"' in panel
    segments = between(panel, 'id="task-progress-segments"', "</div>")
    assert segments.count("<i></i>") == 8
    assert panel.index('id="task-progress-meter"') < panel.index('id="task-log-list"')
    assert panel.count("<button ") == 3
    for button_id, label, title in (
        ("export-task-logs", "导出日志", "导出最近一次任务或扫描日志"),
        ("export-full-task-logs", "完整导出", "导出近期任务和 24 小时内的异常、卡死现场（重启后可导出，ZIP 最大 500 KB）"),
        ("clear-task-logs", "清空日志", "清空日志"),
    ):
        button = between(panel, f'<button id="{button_id}"', "</button>")
        assert f'aria-label="{label}"' in button
        assert f'title="{title}"' in button
        assert "<svg " in button
    assert "<select " not in panel
    assert "<input " not in panel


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
    assert "const [run] = Monitor.exportRuns(state.runs)" in export
    assert "/v1/task-diagnostics/run/${encodeURIComponent(runId)}" in export
    assert "Monitor.exportCurrentRun(batch, runId, run)" in export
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

    queue = between(html, 'class="panel task-queue-panel"', "</section>")
    assert 'id="show-run-details"' in queue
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

    assert result["titleSize"] == "18px"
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
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        page.emulate_media(reduced_motion="reduce")
        html = read("tasks.html")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        html = re.sub(r"<link\b[^>]*>", "", html)
        page.set_content(html)
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=read(name))
        metrics = page.evaluate("""() => {
            document.documentElement.dataset.theme = "green";
            const logList = document.getElementById("task-log-list");
            const queueList = document.getElementById("task-queue-list");
            const queuePanel = document.querySelector(".task-queue-panel");
            const logPanel = document.querySelector(".task-log-panel");

            // Fill log panel with 12 entries so it hits its scroll cap.
            logList.replaceChildren(...Array.from({ length: 12 }, (_, idx) => {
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

            function makeCard(name, state) {
                const card = document.createElement("article");
                card.className = "rail-queue-card";
                const main = document.createElement("div");
                main.className = "rail-queue-main";
                const title = document.createElement("strong");
                title.className = "rail-task-name";
                title.textContent = name;
                const badge = document.createElement("span");
                badge.className = "rail-state";
                badge.textContent = state;
                main.append(title, badge);
                card.append(main);
                return card;
            }

            // 1) 4 queue items -> taller queue panel.
            queueList.replaceChildren(
                makeCard("任务一", "运行中"),
                makeCard("任务二", "等待中"),
                makeCard("任务三", "等待中"),
                makeCard("任务四", "等待中"),
            );
            const fourItemHeight = Math.round(queuePanel.getBoundingClientRect().height);

            // 2) Shrink to 1 item while log panel stays full.
            queueList.replaceChildren(makeCard("任务一", "运行中"));
            const oneItemHeight = Math.round(queuePanel.getBoundingClientRect().height);
            const logHeight = Math.round(logPanel.getBoundingClientRect().height);

            // 3) Shrink to empty state while log panel stays full.
            const empty = document.createElement("div");
            empty.className = "empty-state";
            empty.textContent = "暂无排队或监听任务";
            queueList.replaceChildren(empty);
            const emptyHeight = Math.round(queuePanel.getBoundingClientRect().height);

            // 4) Overflow with 12 queue items -> caps and scrolls internally.
            queueList.replaceChildren(...Array.from({ length: 12 }, (_, idx) => makeCard(`任务 #${idx + 1}`, "等待中")));
            const overflowClientHeight = Math.round(queueList.clientHeight);
            const overflowScrollHeight = Math.round(queueList.scrollHeight);

            return {
                fourItemHeight,
                oneItemHeight,
                emptyHeight,
                logHeight,
                overflowClientHeight,
                overflowScrollHeight,
            };
        }""")
        browser.close()

    assert metrics["fourItemHeight"] > metrics["oneItemHeight"] > metrics["emptyHeight"]
    assert metrics["emptyHeight"] < 200
    assert metrics["oneItemHeight"] < metrics["logHeight"] - 100
    assert metrics["overflowClientHeight"] <= 340
    assert metrics["overflowScrollHeight"] > metrics["overflowClientHeight"]
