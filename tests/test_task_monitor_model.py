import json
import shutil
import subprocess
from pathlib import Path
from typing import Any

import pytest


ROOT = Path(__file__).resolve().parents[1]
MODEL = (
    ROOT
    / "src"
    / "main"
    / "resources"
    / "stowling-web"
    / "task-monitor-model.js"
)
NODE = shutil.which("node")
pytestmark = pytest.mark.skipif(
    NODE is None,
    reason="Node.js is required to exercise the JavaScript monitor model",
)

NODE_RUNNER = """
const fs = require("node:fs");
const vm = require("node:vm");
const source = fs.readFileSync(process.argv[1], "utf8");
globalThis.window = {};
vm.runInThisContext(source, { filename: process.argv[1] });
const result = vm.runInThisContext(`(${process.argv[2]})`);
Promise.resolve(result).then((value) => process.stdout.write(JSON.stringify(value)))
    .catch((error) => { process.stderr.write(String(error)); process.exitCode = 1; });
"""


def _run_model(expression: str) -> Any:
    if NODE is None:
        raise RuntimeError("Node.js is unavailable")
    completed = subprocess.run(
        [NODE, "-e", NODE_RUNNER, str(MODEL), expression],
        check=True,
        capture_output=True,
        encoding="utf-8",
        text=True,
    )
    return json.loads(completed.stdout)


def test_scan_history_is_deduplicated_sorted_and_stays_cleared_until_new_scan() -> None:
    result = _run_model("""
        (() => {
            const logs = window.StowlingTaskMonitorModel.createLogBuffer(5);
            logs.ingest([{runId: 'run-a', taskName: '任务', state: 'RUNNING'}], [], [],
                '2026-11-28T10:00:00.300Z');
            const first = {id: 'scan-a', operation: 'PREVIEW', state: 'PARTIAL',
                finishedAt: '2026-11-28T10:00:00Z', message: '9 / 10 片有效'};
            const history = {session: 'session-a', scans: [first]};
            const added = logs.ingestScans(history);
            const repeated = logs.ingestScans(history);
            const entries = logs.entries();
            logs.clear();
            const replayed = logs.ingestScans(history);
            const cleared = logs.entries();
            logs.ingestScans({...history, scans: [{...first, id: 'scan-b',
                state: 'FAILED', operation: 'CONFIRM', finishedAt: '2026-11-28T10:02:00Z'}]});
            return {added, repeated, replayed, entries, cleared, fresh: logs.entries()};
        })()
    """)
    assert result["added"] == 1
    assert result["repeated"] == result["replayed"] == 0
    assert result["entries"][0]["scanId"] == "scan-a"
    assert result["entries"][0]["operation"] == "PREVIEW"
    assert result["entries"][1]["kind"] == "run"
    assert result["cleared"] == []
    assert result["fresh"][0]["scanId"] == "scan-b"


def test_restock_export_keeps_target_results_after_events_rotate() -> None:
    result = _run_model("""
        (() => {
            const batch = {events: [], truncated: true, restockResult: {runId: "selected",
                targetNotes: [{itemId: "stone_button", message: "可放盒 26 格"}],
                skippedTargets: [{itemId: "stone_slab", reason: "目标箱已满"}]}};
            const model = window.StowlingTaskMonitorModel;
            return [model.exportCurrentRun(batch, "selected"), model.exportCurrentRun(batch, "other")];
        })()
    """)
    assert "可放盒 26 格" in result[0] and "目标箱已满" in result[0]
    assert "stone_button" not in result[1]


def test_summary_keeps_decisions_quantities_and_failures_for_the_selected_run() -> None:
    result = _run_model(
        """
        (() => {
            const event = { runId: "selected", phase: "TASK", step: "6.2.2.2",
                module: "WITHDRAW_ITEMS", kind: "WAIT", operation: "wait", elapsedMillis: 0,
                repeated: 0, time: "2026-11-19T14:00:00Z" };
            const batch = { session: "s", events: [
                { ...event, sequence: 1, details: "PREVIOUS_CYCLE" },
                { ...event, sequence: 2, step: "6.2.2", module: "REPEAT", kind: "LOOP",
                    details: "iteration=2" },
                { ...event, sequence: 3, kind: "STEP", details: "开始取货" },
                { ...event, sequence: 4, kind: "DECISION", details: "boxItems=979; nextLoad=0" },
                { ...event, sequence: 5, details: "等待确认; collected={}; managed={"
                    + "minecraft:shulker_box#" + "a".repeat(64) + "@minecraft:stone=1}" },
                { ...event, sequence: 6, phase: "CLEANUP", kind: "ERROR", details: "收尾失败" },
                { ...event, sequence: 7, runId: "other", details: "OTHER_RUN" }
            ] };
            return window.StowlingTaskMonitorModel.exportCurrentRun(batch, "selected",
                { taskName: "全物品", state: "WAITING" });
        })()
        """
    )
    assert "PREVIOUS_CYCLE" in result
    assert "OTHER_RUN" not in result
    assert "boxItems=979; nextLoad=0" in result
    assert "收尾失败" in result
    assert "任务背包={minecraft:shulker_box#" in result
    assert "全物品" in result


def test_activity_reloads_batches_and_meals_without_replaying_live_status() -> None:
    result = _run_model("""
        (() => {
            const m = window.StowlingTaskMonitorModel;
            const feed = m.createLogBuffer(300);
            const scans = {session: "game", scans: []};
            const activity = [
                ["STAGE", "RUNNING", "已入库橡木栅栏 × 1726"],
                ["STAGE", "RUNNING", "已入库橡木栅栏 × 1726"],
                ["PAUSE", "WAITING", "已暂停，正在进食"],
                ["RESULT", "SUCCEEDED", "已进食"],
                ["RESUME", "RUNNING", "进食结束，已恢复执行"],
                ["PAUSE", "QUEUED", "已完成当前阶段，排队等待继续"]
            ].map(([kind, state, message], id) => ({id, kind, state, message,
                runId: id === 3 ? "meal" : "job", taskName: id === 3 ? "进食" : "补货",
                time: "2026-12-15T18:29:3" + id + "Z"}));
            feed.syncActivity(activity.slice(0, 1), scans);
            feed.syncActivity(activity, scans);
            const same = feed.syncActivity(activity, scans);
            const reloaded = m.createLogBuffer(300);
            reloaded.syncActivity(activity, scans);
            const rows = reloaded.entries().map(m.progressMessage);
            const matches = JSON.stringify(reloaded.entries()) === JSON.stringify(feed.entries());
            feed.syncActivity([], scans);
            return {same, rows, matches, cleared: feed.entries().length};
        })()
    """)
    assert result == {
        "same": False, "matches": True, "cleared": 0,
        "rows": ["已入库橡木栅栏 × 1726", "已入库橡木栅栏 × 1726", "已暂停，正在进食",
                 "已进食", "进食结束，已恢复执行", "已完成当前阶段，排队等待继续"],
    }


def test_activity_syncs_in_place_live_progress_updates_and_final_result() -> None:
    result = _run_model("""
        (() => {
            const m = window.StowlingTaskMonitorModel;
            const feed = m.createLogBuffer(200);
            const scans = {session: "game", scans: []};
            const start = {id: 1, kind: "START", state: "QUEUED", message: "等待调度",
                runId: "r1", taskName: "刷新缓存", time: "2026-12-26T09:17:11.000Z"};
            const s1 = {id: 2, kind: "STAGE", state: "RUNNING", message: "读取容器 · 1 / 3（33%）",
                runId: "r1", taskName: "刷新缓存", time: "2026-12-26T09:17:11.200Z"};
            const s2 = {id: 3, kind: "STAGE", state: "RUNNING", message: "读取容器 · 2 / 3（67%）",
                runId: "r1", taskName: "刷新缓存", time: "2026-12-26T09:17:11.400Z"};
            const done = {id: 4, kind: "RESULT", state: "SUCCEEDED", message: "刷新完成：刷新3个",
                runId: "r1", taskName: "刷新缓存", time: "2026-12-26T09:17:11.600Z"};
            const c1 = feed.syncActivity([start, s1], scans);
            const r1 = feed.entries().map(m.progressMessage);
            const c2 = feed.syncActivity([start, s2], scans);
            const r2 = feed.entries().map(m.progressMessage);
            const c3 = feed.syncActivity([start, done], scans);
            const r3 = feed.entries().map(m.progressMessage);
            return {c1, r1, c2, r2, c3, r3};
        })()
    """)
    assert result == {
        "c1": True, "r1": ["等待调度", "读取容器 · 1 / 3（33%）"],
        "c2": True, "r2": ["等待调度", "读取容器 · 2 / 3（67%）"],
        "c3": True, "r3": ["等待调度", "刷新完成：刷新3个"],
    }


def test_task_progress_stays_cleared_when_older_poll_responses_arrive() -> None:
    tasks = MODEL.with_name("tasks.js").read_text(encoding="utf-8")
    load_start = tasks.index("    async function loadRuns(")
    load_end = tasks.index("\n    }", load_start) + len("\n    }")
    clear_start = tasks.index("    async function clearMonitorLogs()")
    clear_end = tasks.index("\n    }", clear_start) + len("\n    }")
    load_runs = tasks[load_start:load_end]
    clear_logs = tasks[clear_start:clear_end]
    result = _run_model(
        f"""
        (async () => {{
            const Monitor = window.StowlingTaskMonitorModel;
            const taskLogs = Monitor.createLogBuffer(10);
            const state = {{
                runRequestId: 0, lastRunResponseId: 0, clearingLogs: false,
                runs: [], queue: [], triggerStatuses: [], scans: [], scanSession: "",
                scanLogRevision: "", stopArmedRuns: new Set()
            }};
            const elements = {{
                clearLogs: {{ disabled: false }},
                exportLogs: {{ disabled: false }},
                fullExportLogs: {{ disabled: false }},
                monitorMessage: {{ textContent: "", classList: {{ add() {{}}, remove() {{}} }} }}
            }};
            const pendingGets = [];
            const deleteCalls = [];
            const Stowling = {{
                isConnected: () => true,
                handleError: error => {{ throw error; }},
                request: (path, options = {{}}) => {{
                    if (options.method === "DELETE") {{
                        deleteCalls.push(path);
                        return Promise.resolve({{
                            runs: [{{ runId: "active", taskName: "任务", state: "RUNNING", completedSteps: 1 }}],
                            queue: [], triggers: []
                        }});
                    }}
                    return new Promise(resolve => pendingGets.push(resolve));
                }}
            }};
            window.StowlingScanDiagnostics = {{
                history: () => Promise.resolve({{ session: "s1", scans: [] }}),
                clear: () => {{
                    deleteCalls.push("/v1/category-zones/scan-diagnostics");
                    return Promise.resolve({{ session: "s1", scans: [] }});
                }}
            }};
            const isActiveRun = run => ["RUNNING", "WAITING", "INTERRUPTING", "INTERRUPTION_FAILED"].includes(run.state);
            const renderRuntime = () => {{}};
            const renderQueue = () => {{}};
            const renderTaskProgress = () => {{}};
            const showMonitorSync = () => {{}};
            const renderMonitorLogs = () => {{}};
            const updateMoveControls = () => {{}};
            const notifyTaskRuns = () => {{}};
            const scheduleMonitorPoll = () => {{}};
            const appendMonitorLogs = () => taskLogs.ingest(state.runs, state.queue);
            {load_runs}
            {clear_logs}

            const history = {{
                runId: "archived", taskName: "旧任务", state: "SUCCEEDED",
                updatedAt: "2026-12-02T16:08:00Z"
            }};
            const run = {{
                runId: "active", taskName: "任务", state: "RUNNING", completedSteps: 1,
                updatedAt: "2026-12-02T16:09:00Z"
            }};
            const initial = loadRuns();
            pendingGets.shift()({{ runs: [history, run] }});
            await initial;

            const beforeClear = loadRuns();
            await clearMonitorLogs();
            pendingGets.shift()({{ runs: [history, {{ ...run, message: "清空前的迟到记录" }}] }});
            await beforeClear;
            const afterClear = taskLogs.entries().length;

            const older = loadRuns();
            const newer = loadRuns();
            pendingGets.pop()({{ runs: [{{ ...run, completedSteps: 2 }}] }});
            await newer;
            pendingGets.shift()({{ runs: [history, run] }});
            await older;
            const steps = taskLogs.entries().map(entry => entry.completedSteps);
            return {{ afterClear, steps, deleteCalls }};
        }})()
        """
    )
    assert result == {
        "afterClear": 0,
        "steps": [2],
        "deleteCalls": ["/v1/task-runs", "/v1/category-zones/scan-diagnostics"],
    }


def test_log_buffer_prefers_backend_run_timestamps_and_sorts_chronologically() -> None:
    result = _run_model(
        """
        (() => {
            const buffer = window.StowlingTaskMonitorModel.createLogBuffer(10);
            buffer.ingest(
                [
                    {
                        runId: "run-new",
                        taskName: "分类",
                        state: "SUCCEEDED",
                        completedSteps: 12,
                        totalSteps: 12,
                        startedAt: "2026-12-02T16:10:22Z",
                        updatedAt: "2026-12-02T16:11:54Z"
                    },
                    {
                        runId: "run-old",
                        taskName: "掉落物拾取",
                        state: "FAILED",
                        completedSteps: 0,
                        totalSteps: 2,
                        startedAt: "2026-12-02T16:08:10Z",
                        updatedAt: "2026-12-02T16:08:15Z"
                    },
                    {
                        runId: "run-started-only",
                        taskName: "移动",
                        state: "RUNNING",
                        startedAt: "2026-12-02T16:09:00Z"
                    }
                ],
                [],
                [],
                "2026-12-02T16:12:00Z"
            );
            return buffer.entries().map(entry => ({
                taskName: entry.taskName,
                time: entry.time
            }));
        })()
        """
    )
    assert result == [
        {"taskName": "掉落物拾取", "time": "2026-12-02T16:08:15Z"},
        {"taskName": "移动", "time": "2026-12-02T16:09:00Z"},
        {"taskName": "分类", "time": "2026-12-02T16:11:54Z"},
    ]


def test_render_monitor_logs_places_newest_on_top_and_preserves_reading_scroll() -> None:
    tasks = MODEL.with_name("tasks.js").read_text(encoding="utf-8")
    status_start = tasks.index("    function progressStatusText(run)")
    status_fn = tasks[status_start:tasks.index("\n    }", status_start) + len("\n    }")]
    render_start = tasks.index("    function renderMonitorLogs()")
    render_end = tasks.index("\n    }", render_start) + len("\n    }")
    render_fn = tasks[render_start:render_end]
    result = _run_model(
        f"""
        (() => {{
            const taskLogs = window.StowlingTaskMonitorModel.createLogBuffer(10);
            const state = {{ clearingLogs: false, scans: [] }};
            const canManageRuntime = () => true;
            function makeNode(tag, className = "", text = "") {{
                return {{
                    tag, className, textContent: text, children: [],
                    classList: {{ toggle() {{}} }},
                    append(...items) {{ this.children.push(...items); }},
                    replaceChildren(...items) {{ this.children = [...items]; }},
                    querySelectorAll(selector) {{
                        const cls = selector.replace(/^\\./, "");
                        return this.children.filter(item => item.className === cls);
                    }},
                    get scrollHeight() {{ return this.children.length * 60; }},
                    scrollTop: 0
                }};
            }}
            const logList = makeNode("div", "rail-log-list");
            const elements = {{
                logList,
                logCount: {{ textContent: "" }},
                exportLogs: {{ hidden: false }},
                clearLogs: {{ hidden: false, disabled: false }}
            }};
            const Stowling = {{
                element: makeNode,
                emptyState: text => makeNode("div", "empty-state", text),
                handleError: () => {{}}
            }};
            const runStateLabel = s => ({{ SUCCEEDED: "已完成", RUNNING: "运行中" }}[s] || s);
            const Monitor = window.StowlingTaskMonitorModel;
            {status_fn}
            {render_fn}

            taskLogs.ingest([
                {{ runId: "r1", taskName: "旧任务", state: "SUCCEEDED", message: "任务已完成", updatedAt: "2026-12-02T16:08:00Z" }},
                {{ runId: "r2", taskName: "较新任务", state: "SUCCEEDED", updatedAt: "2026-12-02T16:09:00Z" }}
            ]);
            const rowText = row => (row.children[0].children[1]?.textContent || "") + " · " + row.children[1].textContent;
            renderMonitorLogs();
            const initialOrder = logList.children.map(rowText);
            const initialChildTags = logList.children[0].children.map(child => child.tag);
            const initialScroll = logList.scrollTop;

            // Near top with subpixel DPI offset (e.g. 2.5px): stay pinned to top when new log arrives
            logList.scrollTop = 2.5;
            taskLogs.ingest([
                {{ runId: "r3", taskName: "最新任务", state: "RUNNING", message: "抵达北岸收集区", updatedAt: "2026-12-02T16:10:00Z" }}
            ]);
            renderMonitorLogs();
            const pinnedOrder = logList.children.map(rowText);
            const pinnedScroll = logList.scrollTop;

            // Scrolled down reading older entries: keep reading offset when newer row prepends at top
            logList.scrollTop = 50;
            taskLogs.ingest([
                {{ runId: "r4", taskName: "刚刚完成", state: "SUCCEEDED", message: "已取出第 6 个容器中的物资", updatedAt: "2026-12-02T16:11:00Z" }}
            ]);
            renderMonitorLogs();
            const readingOrder = logList.children.map(rowText);
            const readingScroll = logList.scrollTop;

            taskLogs.clear();
            for (const [index, runId] of ["a", "a", "b"].entries()) {{
                taskLogs.ingest([{{ runId, taskName: "分类", state: "RUNNING",
                    message: "存入 {{minecraft:stone=64}}，位置 BlockPosition[x=" + index + ", y=2, z=3]",
                    updatedAt: "2026-12-02T16:12:0" + index + "Z" }}]);
            }}
            renderMonitorLogs();
            const compact = logList.children.map(rowText);
            const rawCount = taskLogs.entries().length;
            taskLogs.syncActivity([1, 2].map(id => ({{id, kind: "STAGE", runId: "a", taskName: "补货",
                time: "2026-12-02T16:13:00Z", state: "RUNNING", message: "已入库石头 × 64"}})),
                {{session: "s", scans: []}});
            renderMonitorLogs();
            return {{ initialOrder, initialChildTags, initialScroll, pinnedOrder, pinnedScroll,
                readingOrder, readingScroll, compact, rawCount, batches: logList.children.map(rowText) }};
        }})()
        """
    )
    assert result == {
        "initialOrder": ["较新任务 · 已完成", "旧任务 · 任务已完成"],
        "initialChildTags": ["div", "p"],
        "initialScroll": 0,
        "pinnedOrder": ["最新任务 · 抵达北岸收集区", "较新任务 · 已完成", "旧任务 · 任务已完成"],
        "pinnedScroll": 0,
        "readingOrder": [
            "刚刚完成 · 已取出第 6 个容器中的物资",
            "最新任务 · 抵达北岸收集区",
            "较新任务 · 已完成",
            "旧任务 · 任务已完成",
        ],
        "readingScroll": 110,
        "compact": ["分类 · 正在存入物品", "分类 · 正在存入物品"],
        "batches": ["补货 · 已入库石头 × 64", "补货 · 已入库石头 × 64"],
        "rawCount": 3,
    }


def test_progress_messages_keep_actions_and_results_without_diagnostics() -> None:
    result = _run_model(
        """
        (() => {
            const {progressMessage} = window.StowlingTaskMonitorModel;
            return [
                ["RUNNING", "取出 {minecraft:stone=32}，位置 BlockPosition[x=-7, y=64, z=2]"],
                ["WAITING", "等待容器打开 BlockPosition[x=1, y=2, z=3]"],
                ["RUNNING", "正在前往 北岸 (1, 64, 9)"],
                ["RUNNING", "调用接口 NavigationPort.startInteraction(target=...)"],
                ["FAILED", "第 1.2 步（MOVE_TO_COORDINATE）执行失败: 目标维度不匹配"],
                ["FAILED", "storage.confirm: timeout"],
                ["SUCCEEDED", "分类结束。已分 256 件，异常 0 条"],
                ["FAILED", "分类结束。已分 12 件，异常 2 条，未核对来源箱 [BlockPosition[x=8, y=9, z=0]]"]
            ].map(([state, message]) => progressMessage({state, message}));
        })()
        """
    )
    assert result == [
        "正在取出物品", "等待开箱", "正在前往 北岸", "", "目标维度不匹配",
        "请查看日志", "已分 256 件", "已分 12 件，异常 2 条，有物品待核对",
    ]


def test_refresh_count_stays_in_meter_and_keeps_skips_and_results_in_history() -> None:
    result = _run_model(
        """
        (() => {
            const monitor = window.StowlingTaskMonitorModel;
            const logs = monitor.createLogBuffer();
            function submit(state, message) {
                logs.ingest([{runId: "r", taskName: "夜间盘点", state, message}]);
            }
            submit("RUNNING", "刷新「石材区」");
            for (let i = 0; i <= 300; i++) {
                submit("RUNNING", "刷新「石材区」 " + i + "/300");
                submit("WAITING", "刷新「石材区」 " + i + "/300");
            }
            submit("RUNNING", "已跳过「木材区」区块未加载");
            submit("RUNNING", "刷新「南区」 0/1");
            submit("SUCCEEDED", "已刷新 300 个容器，跳过 1 个区域、1 个容器。「南区」(1, 2, 3) 打不开");
            return logs.entries().map(monitor.progressMessage);
        })()
        """
    )
    assert result == ["已跳过「木材区」区块未加载", "已刷新 300 个容器，跳过 1 个区域、1 个容器"]


def test_restock_progress_parses_meter_and_keeps_chinese_guidance_clean() -> None:
    result = _run_model(
        """
        (() => {
            const monitor = window.StowlingTaskMonitorModel;
            const logs = monitor.createLogBuffer();
            const submit = (state, message) => logs.ingest([{runId: "r-craft", taskName: "自动合成补货", state, message}]);
            submit("RUNNING", "正在盘点原料区 · 1/12 箱");
            submit("RUNNING", "正在盘点原料区 · 2/12 箱");
            submit("RUNNING", "正在盘点原料区 · 12/12 箱");
            submit("RUNNING", "正在确认石质压力板的库存 · 本轮 0/9 盒");
            submit("RUNNING", "正在合成橡木木板（用于制作箱子） · 第 1/2 步 · 本轮 3/9 盒");
            submit("RUNNING", "正在送回石质压力板 · 3 盒 · 本轮 6/9 盒");
            submit("SUCCEEDED", "已达每轮合成总上限；本轮合成 9 / 9 盒；已补 15552 件");
            return {
                chestMeter: monitor.restockProgress({state: "RUNNING", message: "正在盘点原料区 · 3/12 箱"}),
                boxMeter: monitor.restockProgress({state: "RUNNING", message: "正在合成石质压力板 · 本轮 3/9 盒"}),
                history: logs.entries().map(monitor.progressMessage)
            };
        })()
        """
    )
    assert result == {
        "chestMeter": {"done": 3, "total": 12, "label": "3/12 箱", "detail": "正在盘点原料区"},
        "boxMeter": {"done": 3, "total": 9, "label": "3/9 盒", "detail": "正在合成石质压力板"},
        "history": [
            "正在盘点原料区",
            "正在确认石质压力板的库存",
            "正在合成橡木木板（用于制作箱子） · 第 1/2 步",
            "正在送回石质压力板 · 3 盒",
            "已补 15552 件",
        ],
    }


def test_render_task_progress_tracks_active_or_latest_run_steps() -> None:
    tasks = MODEL.with_name("tasks.js").read_text(encoding="utf-8")
    start = tasks.index("    function runScoreTime(run)")
    end = tasks.index("    /**\n     * @returns {void}\n     */\n    function appendMonitorLogs()", start)
    helpers = tasks[start:end]
    result = _run_model(
        f"""
        (() => {{
            const state = {{ runs: [], queue: [] }};
            const runStateLabel = s => ({{
                QUEUED: "排队中", RUNNING: "运行中", WAITING: "等待中",
                INTERRUPTING: "正在中断", INTERRUPTION_FAILED: "中断收尾失败，队列暂停",
                SUCCEEDED: "已完成", FAILED: "失败", CANCELLED: "已取消"
            }}[s] || s);
            const Monitor = window.StowlingTaskMonitorModel;
            const segments = Array.from({{ length: 8 }}, () => ({{
                filled: false,
                classList: {{
                    remove(name) {{ if (name === "is-filled") this.owner.filled = false; }},
                    toggle(name, force) {{ if (name === "is-filled") this.owner.filled = Boolean(force); }}
                }}
            }}));
            segments.forEach(seg => {{ seg.classList.owner = seg; }});
            const elements = {{
                progressLabel: {{ textContent: "" }},
                progressValue: {{ textContent: "" }},
                progressSegments: {{ children: segments, dataset: {{}} }},
                progressDetail: {{ textContent: "", hidden: true }}
            }};
            {helpers}
            function snapshot() {{
                return {{
                    label: elements.progressLabel.textContent,
                    value: elements.progressValue.textContent,
                    state: elements.progressSegments.dataset.state,
                    filled: segments.filter(s => s.filled).length,
                    detail: elements.progressDetail.textContent
                }};
            }}

            renderTaskProgress();
            const idle = snapshot();

            state.runs = [
                {{ runId: "r-wait", taskName: "分类", state: "WAITING", completedSteps: 0, totalSteps: 1, message: "等待中", updatedAt: "2026-12-02T16:11:00Z" }},
                {{ runId: "r-run", taskName: "自动进食", state: "RUNNING", completedSteps: 0, totalSteps: 1, message: "正在进食", updatedAt: "2026-12-02T16:12:00Z" }}
            ];
            renderTaskProgress();
            const runningOverWaiting = snapshot();

            state.runs = [
                {{ runId: "r1", taskName: "自动进食", state: "SUCCEEDED", completedSteps: 1, totalSteps: 1, message: "已进食", updatedAt: "2026-12-02T16:12:00Z" }}
            ];
            state.queue = [
                {{ runId: "r-q", taskName: "刷新缓存", state: "QUEUED", completedSteps: 0, totalSteps: 1, message: "排队等待" }}
            ];
            renderTaskProgress();
            const queuedOverHistory = snapshot();

            state.queue = [];
            state.runs = [
                {{ runId: "r1", taskName: "自动进食", state: "SUCCEEDED", completedSteps: 1, totalSteps: 1, message: "已进食", updatedAt: "2026-12-02T16:12:00Z" }},
                {{ runId: "r2", taskName: "分类", state: "SUCCEEDED", completedSteps: 1, totalSteps: 1, message: "分类完成", updatedAt: "2026-12-02T16:11:00Z" }}
            ];
            renderTaskProgress();
            const latestCompleted = snapshot();

            state.runs = [];
            renderTaskProgress();
            const cleared = snapshot();

            state.runs = [{{runId: "r3", taskName: "夜间盘点", state: "WAITING",
                message: "刷新「石材区」 100/300", totalSteps: 1}}];
            renderTaskProgress();
            const refresh = snapshot();
            state.runs[0].message = "刷新「B区」 0/1";
            renderTaskProgress();
            const nextArea = snapshot();

            state.runs = [{{runId: "r-single", taskName: "刷新缓存", state: "RUNNING",
                message: "前往容器", completedSteps: 0, totalSteps: 1}}];
            renderTaskProgress();
            const singleContainer = snapshot();
            state.runs = [{{runId: "r-multi", taskName: "刷新缓存", state: "RUNNING",
                message: "读取容器", completedSteps: 1, totalSteps: 3}}];
            renderTaskProgress();
            const multiContainer = snapshot();

            const meters = ["RUNNING", "WAITING", "FAILED", "CANCELLED", "INTERRUPTION_FAILED"]
                .map(state => progressMeterState({{ state, completedSteps: 3, totalSteps: 8 }}, 8));
            const zero = progressMeterState({{ state: "RUNNING", completedSteps: 0, totalSteps: 8 }}, 8);
            const failed = progressMeterState({{ state: "FAILED", completedSteps: 0, totalSteps: 1 }}, 8);
            const paused = progressMeterState({{ state: "WAITING", message: "分类已暂停：正在进食",
                completedSteps: 1, totalSteps: 4 }}, 8);
            const active = progressMeterState({{ state: "WAITING", message: "正在批量取出", totalSteps: 1 }}, 8);
            return {{ idle, runningOverWaiting, queuedOverHistory, latestCompleted, cleared, meters,
                zero, failed, paused, active, refresh, nextArea, singleContainer, multiContainer }};
        }})()
        """
    )
    assert result == {
        "idle": {"label": "暂无运行任务", "value": "空闲", "state": "idle", "filled": 0, "detail": ""},
        "runningOverWaiting": {"label": "自动进食", "value": "运行中 · 0 / 1（0%）", "state": "flowing", "filled": 0, "detail": "正在进食"},
        "queuedOverHistory": {"label": "刷新缓存", "value": "排队中", "state": "queued", "filled": 0, "detail": ""},
        "latestCompleted": {"label": "自动进食", "value": "已完成", "state": "succeeded", "filled": 8, "detail": "已进食"},
        "cleared": {"label": "暂无运行任务", "value": "空闲", "state": "idle", "filled": 0, "detail": ""},
        "refresh": {"label": "刷新石材区", "value": "100 / 300（33%）", "state": "running", "filled": 2, "detail": ""},
        "nextArea": {"label": "刷新B区", "value": "0 / 1（0%）", "state": "flowing", "filled": 0, "detail": ""},
        "singleContainer": {"label": "刷新缓存", "value": "运行中 · 0 / 1（0%）", "state": "flowing", "filled": 0, "detail": "前往容器"},
        "multiContainer": {"label": "刷新缓存", "value": "运行中 · 1 / 3（33%）", "state": "running", "filled": 2, "detail": "读取容器"},
        "meters": [
            {"tone": "running", "filled": 3, "label": "运行中 · 3 / 8（38%）"},
            {"tone": "warning", "filled": 3, "label": "等待中 · 3 / 8（38%）"},
            {"tone": "failed", "filled": 3, "label": "失败 · 3 / 8（38%）"},
            {"tone": "cancelled", "filled": 3, "label": "已取消 · 3 / 8（38%）"},
            {"tone": "failed", "filled": 3, "label": "收尾失败 · 3 / 8（38%）"},
        ],
        "zero": {"tone": "flowing", "filled": 0, "label": "运行中 · 0 / 8（0%）"},
        "failed": {"tone": "failed", "filled": 0, "label": "失败"},
        "paused": {"tone": "warning", "filled": 2, "label": "已暂停 · 1 / 4（25%）"},
        "active": {"tone": "flowing", "filled": 0, "label": "等待中"},
    }


def test_monitor_polling_accelerates_while_runs_are_live_and_slows_when_idle() -> None:
    tasks = MODEL.with_name("tasks.js").read_text(encoding="utf-8")
    live_start = tasks.index("    function hasLiveRuns()")
    live_end = tasks.index("    /**\n     * @returns {Promise<void>}\n     */\n    async function loadRuns()", live_start)
    helpers = tasks[live_start:live_end]
    result = _run_model(
        f"""
        (() => {{
            const state = {{ runs: [], queue: [], monitorTimer: 0 }};
            const delays = [];
            const isActiveRun = run => ["RUNNING", "WAITING", "INTERRUPTING", "INTERRUPTION_FAILED"].includes(run.state);
            const Stowling = {{ isConnected: () => true }};
            const elements = {{ monitorMessage: {{ textContent: "", classList: {{ add() {{}} }} }} }};
            const updateMoveControls = () => {{}};
            const loadRuns = () => Promise.resolve();
            window.clearTimeout = () => {{}};
            window.setTimeout = (_fn, delay) => {{
                delays.push(delay);
                return delays.length;
            }};
            {helpers}

            scheduleMonitorPoll();
            state.runs = [{{ runId: "r1", state: "RUNNING" }}];
            scheduleMonitorPoll();
            state.runs = [{{ runId: "r1", state: "SUCCEEDED" }}];
            state.queue = [{{ runId: "r2", state: "QUEUED" }}];
            scheduleMonitorPoll();
            state.queue = [];
            scheduleMonitorPoll();
            return delays;
        }})()
        """
    )
    assert result == [3000, 1000, 1000, 3000]


def test_run_exports_are_separate_and_compact_without_losing_errors() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const event = { runId: "selected", phase: "TASK", step: "1", module: "PICKUP",
                kind: "WAIT", operation: "pickup", details: "waiting", elapsedMillis: 0,
                time: "2026-11-19T13:40:00Z", repeated: 0 };
            const batch = { session: "s", firstAvailable: 1, latestSequence: 6, events: [
                { ...event, sequence: 1 },
                { ...event, sequence: 2, elapsedMillis: 1000 },
                { ...event, sequence: 3, runId: "other", details: "OTHER_RUN_SECRET" },
                { ...event, sequence: 4, kind: "CALL", details: "INTERFACE_DETAIL" },
                { ...event, sequence: 5, kind: "ERROR", details: "OUTSIDE_SAFE_AREA" },
                { ...event, sequence: 6, phase: "CLEANUP", kind: "ERROR",
                    details: "RECOVERY_PENDING" }
            ] };
            const runs = model.exportRuns([
                { runId: "selected", state: "INTERRUPTION_FAILED",
                    updatedAt: "2026-11-19T13:41:50Z" },
                { runId: "queued", state: "QUEUED", updatedAt: "2026-11-19T13:44:00Z" },
                { runId: "older", state: "SUCCEEDED", updatedAt: "2026-11-19T13:39:00Z" }
            ]);
            return { compact: model.exportDiagnostics(batch, "selected", false),
                detailed: model.exportDiagnostics(batch, "selected", true),
                runs: runs.map((run) => run.runId) };
        })()
        """
    )
    assert result["runs"] == ["selected", "older"]
    assert "OTHER_RUN_SECRET" not in result["compact"]
    assert "OTHER_RUN_SECRET" not in result["detailed"]
    assert "INTERFACE_DETAIL" not in result["compact"]
    assert "INTERFACE_DETAIL" in result["detailed"]
    assert result["compact"].count("waiting") == 1
    assert "OUTSIDE_SAFE_AREA" in result["compact"]
    assert "RECOVERY_PENDING" in result["compact"]


def test_single_run_download_includes_diagnostics_after_clearing_progress() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const log = model.createLogBuffer(300);
            const event = {
                sequence: 1, time: "2026-11-19T10:00:00Z", runId: "run-1",
                phase: "TASK", step: "2.2.1", module: "DEPOSIT_ITEMS_TO_CONTAINERS",
                kind: "WAIT", operation: "deposit.confirm", elapsedMillis: 8000,
                repeated: 19, details: "planned=64; pickedUp=64; outgoing=64; actual=0"
            };
            const batch = { events: [
                event,
                { ...event, sequence: 2, kind: "INVENTORY", operation: "inventory.compare",
                    details: "物品数量变化" },
                { ...event, sequence: 3, kind: "DECISION", operation: "cache.packBatch",
                    details: "nextLoad=64" }
            ] };
            const run = { runId: "run-1", taskName: "全物品", state: "WAITING" };
            log.ingest([run]);
            log.clear();
            const exported = model.exportCurrentRun(batch, run.runId, run);
            return { exported, entries: log.entries() };
        })()
        """
    )
    assert result["entries"] == []
    assert "等待确认" in result["exported"]
    assert "planned=64; pickedUp=64" in result["exported"]
    assert "已等待 8 秒" in result["exported"]
    assert "物品数量变化" in result["exported"]
    assert "nextLoad=64" in result["exported"]


def test_summary_describes_configuration_without_dumping_the_snapshot_or_calls() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const run = { runId: "selected", taskName: "拾取", state: "SUCCEEDED" };
            const event = { runId: "selected", phase: "TASK", step: "1", module: "PICKUP",
                sequence: 1, time: "2026-11-25T00:00:00Z", elapsedMillis: 0, repeated: 0 };
            const context = {
                capturedAt: "2026-11-24T23:59:00Z",
                versions: { stowling: "0.1.0-alpha.302", minecraft: "26.2", java: "25" },
                task: { parameters: { cacheLocationRef: "region:cache" } },
                taskSettings: { pickupRadius: 8, cachePolicy: { enabled: false } },
                lockedSlots: [0, 8, 12],
                coordinates: [{ id: "pickup", x: 5, y: -43, z: 32 }],
                regions: [{ id: "cache", firstX: 3, firstY: -44, firstZ: 32 }],
                categoryZones: [{ bindings: [{ standingArea: { minX: 4, maxX: 4 } }] }],
                warehouses: [{ members: ["region:cache"] }],
                storageSettings: { cleanupEnabled: false }
            };
            const batch = { context, events: [
                { ...event, kind: "CALL", operation: "NavigationPort.startInteraction",
                    details: "target=5,-43,32; avoidPickups=false" },
                { ...event, sequence: 2, kind: "RETURN", operation: "NavigationPort.startInteraction",
                    details: "ARRIVED" },
                { ...event, sequence: 3, kind: "DECISION", operation: "navigation.reach",
                    details: "player=(5.5,-45,34.5); inRange=true; pathActive=true" },
                { ...event, sequence: 4, runId: "other", kind: "ERROR", details: "OTHER_RUN" }
            ] };
            const log = model.createLogBuffer(10);
            log.ingest([run]);
            return { text: model.exportCurrentRun(batch, "selected", run),
                visible: JSON.stringify(log.entries()) };
        })()
        """
    )
    text = result["text"]
    assert "Stowling 版本：0.1.0-alpha.302" in text
    assert "NavigationPort.startInteraction" not in text
    assert "player=(5.5,-45,34.5)" in text
    assert "OTHER_RUN" not in text
    assert "1 条绑定" in text
    assert "锁定背包栏位：0、8、12" in text
    assert "cachePolicy" not in text
    assert "NavigationPort" not in result["visible"]
    assert "cacheLocationRef" not in result["visible"]


def test_summary_groups_checks_until_target_result_or_action_changes() -> None:
    text = _run_model("""
        (() => {
            const check = (second, target, outcome) => ({
                time: `2026-12-11T10:00:0${second}Z`, runId: "r", step: "1", kind: "DECISION",
                operation: "navigation.reach",
                details: `target=${target}; player=(${second},0,0); inRange=${outcome}`
            });
            return window.StowlingTaskMonitorModel.exportCurrentRun({events: [
                check(0, "箱一", false), check(1, "箱一", false), check(2, "箱一", true),
                check(3, "箱二", false), {runId: "r", kind: "ERROR", details: "打开失败"},
                check(5, "箱二", false)
            ]}, "r");
        })()
    """)
    assert "箱一 · 尚未够到，记录 2 次，历时 1 秒，最后位置 (1,0,0)" in text
    assert "箱一 · 可交互，记录 1 次" in text
    before, after = text.split("打开失败")
    assert "箱二 · 尚未够到，记录 1 次" in before and "箱二 · 尚未够到，记录 1 次" in after


@pytest.mark.parametrize("full", [False, True])
def test_download_fetches_complete_run_data_and_names_the_file_with_the_mod_version(full: bool) -> None:
    source = MODEL.with_name("tasks.js").read_text(encoding="utf-8")
    start = source.index("    async function exportMonitorLogs(")
    end = source.index("\n    }", start) + len("\n    }")
    handler = source[start:end]
    result = _run_model(
        f"""
        (async () => {{
            const Monitor = window.StowlingTaskMonitorModel;
            const state = {{ runs: [{{ runId: "selected", state: "SUCCEEDED" }}] }};
            const requests = [];
            let download;
            const elements = {{fullExportLogs: {{}}}};
            const fetch = async path => {{
                requests.push(path);
                return new Response("server-archive", {{headers: {{
                    "Content-Type": "application/zip", "X-Stowling-Version": "0.1.0-alpha.302"
                }}}});
            }};
            const Stowling = {{ request: async path => {{
                requests.push(path);
                return {{ context: {{ versions: {{ stowling: "0.1.0-alpha.302" }} }},
                    events: [] }};
            }}, handleError: error => {{ throw error; }} }};
            const downloadLog = (blob, name) => {{ download = {{ blob, name }}; }};
            {handler}
            if ({json.dumps(full)}) state.runs = [];
            if ({json.dumps(full)}) state.scans = [{{ id: "recent", finishedAt: "2026-12-11T11:44:00Z" }}];
            await exportMonitorLogs({json.dumps(full)});
            return {{ requests, name: download.name, type: download.blob.type,
                text: await download.blob.text() }};
        }})()
        """
    )
    assert result["requests"] == ["/v1/task-diagnostics/archive" if full else "/v1/task-diagnostics/run/selected"]
    assert "0.1.0-alpha.302" in result["name"]
    if full:
        assert result["text"] == "server-archive"
        assert result["name"].endswith(".zip") and result["type"] == "application/zip"
    else:
        assert result["name"].endswith(".txt") and "Stowling 版本：0.1.0-alpha.302" in result["text"]


def test_export_keeps_paused_main_task_while_eating_and_merges_only_its_meals() -> None:
    source = MODEL.with_name("tasks.js").read_text(encoding="utf-8")
    start = source.index("    async function exportMonitorLogs(")
    handler = source[start:source.index("\n    }", start) + len("\n    }")]
    result = _run_model("""
        (async () => {
            const Monitor = window.StowlingTaskMonitorModel;
            const time = n => `2026-12-18T10:00:${String(n).padStart(2,"0")}Z`;
            const run = (runId, taskId, state, first, last) => ({
                runId, taskId, taskName: taskId === "food" ? "金萝卜" : "分类",
                state, startedAt: time(first), updatedAt: time(last)
            });
            const state = {triggerStatuses: [{type:"FOOD_LEVEL_AT_OR_BELOW", targetTaskId:"food"}],
                scans: [{id:"scan", finishedAt:time(12)}], runs: [
                    run("before","food","SUCCEEDED",0,1), run("main","sort","WAITING",2,10),
                    run("other","x","SUCCEEDED",5,6), run("first","food","SUCCEEDED",7,8),
                    run("second","food","RUNNING",10,13), run("queued","x","QUEUED",15,15)
                ]};
            const events = [
                ["main",3,"RUNNING","分类开始"], ["other",6,"SUCCEEDED","无关任务"],
                ["main",7,"WAITING","第一次暂停"], ["first",8,"SUCCEEDED","第一次已进食"],
                ["main",9,"RUNNING","第一次恢复"], ["main",10,"WAITING","第二次暂停"],
                ["second",13,"RUNNING","正在吃第二根"]
            ].map(([runId, n, operation, details], sequence) =>
                ({runId,time:time(n),sequence,operation,details,kind:"STATE"}));
            const requests = [];
            const Stowling = {request: async path => {
                const id = path.split("/").pop();
                requests.push(id);
                return {session:"s", context:{task:{name:"原分类配置"}},
                    events:events.filter(event => event.runId === id)};
            }, handleError: e => {throw e;}};
            let file;
            const downloadLog = (blob,name) => {file = {blob,name};};
            """ + handler + """
            await exportMonitorLogs();
            return {requests,name:file.name,text:await file.blob.text()};
        })()
    """)
    assert sorted(result["requests"]) == ["first", "main", "second"]
    assert "task-log-main-" in result["name"]
    text = result["text"]
    assert "任务：分类" in text and "启动任务：原分类配置" in text
    assert "无关任务" not in text and text.count("【金萝卜】") == 2
    order = ["分类开始", "第一次暂停", "第一次已进食", "第一次恢复", "第二次暂停", "正在吃第二根", "【结果】"]
    assert [text.index(part) for part in order] == sorted(text.index(part) for part in order)


def test_finished_main_export_excludes_outside_meals_and_preserves_scan_and_food_fallbacks() -> None:
    result = _run_model("""
        (() => {
            const m = window.StowlingTaskMonitorModel;
            const time = n => `2026-12-18T10:00:0${n}Z`;
            const task = (runId, taskId, start, end) => ({runId, taskId, state:"SUCCEEDED",
                startedAt:time(start), updatedAt:time(end), taskName:"同名任务"});
            const main = task("a","main",0,6), meal = task("b","eat",2,5), later = task("c","eat",7,8);
            const state = {runs:[main,meal,later], eatingTaskIds:["eat"]};
            const chosen = m.logExportTarget(state);
            const event = (runId,sequence,n,operation,details) =>
                ({sequence,runId,time:time(n),kind:"STATE",operation,details});
            const batch = {session:"s",events:[event("a",3,3,"RUNNING","开始分类"),
                event("a",6,6,"SUCCEEDED","完成分类")]};
            const log = {session:"s",events:[event("b",2,2,"RUNNING","排队时的进食"),
                event("b",4,4,"FAILED","食物不足"),event("b",7,6,"RUNNING","结束后的进食"),
                event("other",5,5,"RUNNING","无关任务")]};
            const text = m.exportCurrentRun(batch,"a",main,[{meal,log},{meal,log:null},
                {meal,log:{session:"other",events:[event("b",5,5,"RUNNING","其他会话")]}}]);
            const scan = m.logExportTarget({...state,scans:[{id:"scan",finishedAt:time(7)}]});
            const only = m.logExportTarget({...state,runs:[meal,later]});
            return {main:chosen.run.runId, meals:chosen.meals.map(r=>r.runId),
                scan:scan.scan.id,only:only.run.runId,text};
        })()
    """)
    assert (result["main"], result["meals"], result["scan"], result["only"]) == ("a", ["b"], "scan", "c")
    text = result["text"]
    assert "食物不足" in text and "部分进食明细" in text and "完成分类" in text
    assert all(part not in text for part in ("排队时的进食", "结束后的进食", "无关任务", "其他会话"))


def test_old_runs_report_missing_metadata_without_using_current_configuration() -> None:
    result = _run_model(
        """
        window.StowlingTaskMonitorModel.exportCurrentRun({ events: [] }, "old-run")
        """
    )
    assert "Stowling 版本：未记录" in result
    assert "该运行未记录启动配置快照" in result


@pytest.mark.parametrize("has_run", [False, True])
def test_monitor_export_downloads_latest_scan_without_fetching_task_data(has_run: bool) -> None:
    source = MODEL.with_name("tasks.js").read_text(encoding="utf-8")
    start = source.index("    async function exportMonitorLogs(")
    end = source.index("\n    }", start) + len("\n    }")
    handler = source[start:end]
    runs = [{"runId": "old", "state": "SUCCEEDED", "updatedAt": "2026-11-28T09:00:00Z"}]
    result = _run_model(f"""
        (async () => {{
            const Monitor = window.StowlingTaskMonitorModel;
            const state = {{runs: {json.dumps(runs if has_run else [])}, scans: [
                {{id: 'scan-a', finishedAt: '2026-11-28T10:00:00Z'}}]}};
            const requests = [];
            const Stowling = {{request: async path => {{ requests.push(path); }},
                handleError: error => {{ throw error; }} }};
            window.StowlingScanDiagnostics = {{download: async id => requests.push('scan:' + id)}};
            {handler}
            await exportMonitorLogs();
            return requests;
        }})()
    """)
    assert result == ["scan:scan-a"]


def test_full_diagnostic_export_is_independent_of_the_small_visible_log_buffer() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const batch = { session: "s", firstAvailable: 1, latestSequence: 4,
                events: [1, 2, 3, 4].map((sequence) => ({
                    sequence, time: "2026-11-19T10:00:00Z", runId: "r", phase: "TASK",
                    step: "1", module: "PICKUP", kind: "CALL", operation: `call-${sequence}`,
                    details: "", elapsedMillis: 0, repeated: 0
                })) };
            const log = model.createLogBuffer(2);
            log.ingest([1, 2, 3, 4].map(n => ({ runId: `r-${n}`, completedSteps: n })));
            return { visible: log.entries().length, exported: model.exportDiagnostics(batch) };
        })()
        """
    )
    assert result["visible"] == 2
    assert "call-1" in result["exported"]
    assert "call-4" in result["exported"]


def test_queue_entries_mix_priority_fifo_and_run_deduplication() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const entries = model.queueEntries(
                [
                    {
                        runId: "run-int",
                        taskId: "task-int",
                        taskName: "异常收尾",
                        priority: "URGENT",
                        state: "INTERRUPTION_FAILED",
                        message: "收尾失败"
                    },
                    {
                        runId: "run-wait",
                        taskId: "task-wait",
                        taskName: "等待任务",
                        priority: "NORMAL",
                        state: "WAITING",
                        message: "等待资源"
                    },
                    {
                        runId: "run-done",
                        taskId: "task-done",
                        taskName: "已完成任务",
                        priority: "URGENT",
                        state: "SUCCEEDED",
                        message: "已完成"
                    },
                    {
                        runId: "queue-b",
                        taskId: "task-b",
                        taskName: "任务B",
                        priority: "NORMAL",
                        state: "QUEUED",
                        message: "旧队列消息"
                    },
                    {
                        runId: "queue-c",
                        taskId: "task-c",
                        taskName: "任务C",
                        priority: "NORMAL",
                        state: "QUEUED",
                        message: "排队C"
                    }
                ],
                [
                    {
                        runId: "queue-a",
                        taskId: "task-a",
                        taskName: "任务A",
                        priority: "URGENT",
                        state: "QUEUED",
                        message: "排队A"
                    },
                    {
                        runId: "queue-b",
                        taskId: "task-b",
                        taskName: "任务B",
                        priority: "NORMAL",
                        state: "QUEUED",
                        message: "队列B"
                    },
                    {
                        runId: "queue-c",
                        taskId: "task-c",
                        taskName: "任务C",
                        priority: "NORMAL",
                        state: "QUEUED",
                        message: "排队C"
                    }
                ],
                [
                    {
                        triggerId: "trigger-urgent",
                        triggerName: "紧急监听",
                        targetTaskId: "task-urgent",
                        targetTaskName: "紧急任务",
                        priority: "URGENT",
                        state: "IDLE",
                        message: "等待条件"
                    },
                    {
                        triggerId: "trigger-b",
                        triggerName: "任务B监听",
                        targetTaskId: "task-b",
                        targetTaskName: "任务B",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "已触发"
                    },
                    {
                        triggerId: "trigger-bg",
                        triggerName: "后台监听",
                        targetTaskId: "task-bg",
                        targetTaskName: "后台任务",
                        priority: "BACKGROUND",
                        state: "COOLDOWN",
                        message: "冷却中"
                    }
                ]
            );
            return {
                summary: entries.map((entry) => ({
                    key: entry.key,
                    kind: entry.kind,
                    state: entry.state,
                    message: entry.message
                })),
                queueBCount: entries.filter(
                    (entry) => entry.key === "run:queue-b"
                ).length,
                taskKinds: entries
                    .filter((entry) => entry.taskId === "task-b")
                    .map((entry) => entry.kind)
            };
        })()
        """
    )

    summary = result["summary"]
    assert [entry["key"] for entry in summary] == [
        "run:run-int",
        "run:run-wait",
        "run:queue-a",
        "run:queue-b",
        "run:queue-c",
        "trigger:task-urgent",
        "trigger:task-b",
        "trigger:task-bg",
    ]
    assert summary[0]["state"] == "INTERRUPTION_FAILED"
    assert summary[3]["message"] == "队列B"
    assert result["queueBCount"] == 1
    assert result["taskKinds"] == ["run", "trigger"]


def test_queue_entries_preserve_backend_queue_order_over_legacy_priority() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const entries = model.queueEntries(
                [
                    {
                        runId: "active-restock",
                        taskId: "t-restock",
                        taskName: "自动合成补货",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "制作中"
                    }
                ],
                [
                    {
                        runId: "queued-manual",
                        taskId: "t-manual",
                        taskName: "手动收集",
                        priority: "NORMAL",
                        state: "QUEUED",
                        message: "排队"
                    },
                    {
                        runId: "queued-restock",
                        taskId: "t-sched-restock",
                        taskName: "定时补货",
                        priority: "BACKGROUND",
                        state: "QUEUED",
                        message: "排队"
                    },
                    {
                        runId: "queued-pickup",
                        taskId: "t-pickup",
                        taskName: "掉落物拾取",
                        priority: "URGENT",
                        state: "QUEUED",
                        message: "排队"
                    }
                ],
                []
            );
            return entries.map((entry) => entry.key);
        })()
        """
    )
    assert result == [
        "run:active-restock",
        "run:queued-manual",
        "run:queued-restock",
        "run:queued-pickup",
    ]


def test_queue_entries_group_triggers_and_keep_trigger_messages() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const entries = model.queueEntries(
                [
                    {
                        runId: "shared-run",
                        taskId: "task-shared",
                        taskName: "共享任务",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行中"
                    }
                ],
                [],
                [
                    {
                        triggerId: "food-trigger",
                        triggerName: "饥饿监听",
                        targetTaskId: "task-auto",
                        targetTaskName: "自动进食",
                        priority: "NORMAL",
                        state: "IDLE",
                        message: "等待饱食度"
                    },
                    {
                        triggerId: "food-trigger",
                        triggerName: "重复监听",
                        targetTaskId: "task-auto",
                        targetTaskName: "自动进食",
                        priority: "URGENT",
                        state: "ERROR",
                        message: "不应保留"
                    },
                    {
                        triggerId: "read-trigger",
                        triggerName: "读取监听",
                        targetTaskId: "task-auto",
                        targetTaskName: "自动进食",
                        priority: "URGENT",
                        state: "ERROR",
                        message: "读取失败"
                    },
                    {
                        triggerId: "shared-trigger",
                        triggerName: "共享监听",
                        targetTaskId: "task-shared",
                        targetTaskName: "共享任务",
                        priority: "BACKGROUND",
                        state: "IDLE",
                        message: "等待缓存"
                    }
                ]
            );
            const grouped = entries.find(
                (entry) => entry.key === "trigger:task-auto"
            );
            const shared = entries.filter(
                (entry) => entry.taskId === "task-shared"
            );
            return {
                grouped: {
                    taskName: grouped.taskName,
                    priority: grouped.priority,
                    state: grouped.state,
                    message: grouped.message,
                    triggerIds: grouped.triggers.map(
                        (trigger) => trigger.triggerId
                    )
                },
                sharedKinds: shared.map((entry) => entry.kind)
            };
        })()
        """
    )

    grouped = result["grouped"]
    assert grouped["taskName"] == "自动进食"
    assert grouped["priority"] == "URGENT"
    assert grouped["state"] == "ERROR"
    assert grouped["triggerIds"] == ["food-trigger", "read-trigger"]
    assert "等待饱食度" in grouped["message"]
    assert "读取失败" in grouped["message"]
    assert "不应保留" not in grouped["message"]
    assert result["sharedKinds"] == ["run", "trigger"]


def test_log_buffer_records_only_state_message_or_progress_changes() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const buffer = model.createLogBuffer(20);
            const first = buffer.ingest(
                [
                    {
                        runId: "run-1",
                        taskId: "task-1",
                        taskName: "任务一",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "正在运行",
                        completedSteps: 1,
                        totalSteps: 3,
                        updatedAt: "2026-11-16T01:00:00Z"
                    },
                    {
                        runId: "queue-1",
                        taskId: "task-q",
                        taskName: "排队任务",
                        priority: "BACKGROUND",
                        state: "QUEUED",
                        message: "排队等待",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T01:00:00Z"
                    }
                ],
                [
                    {
                        runId: "queue-1",
                        taskId: "task-q",
                        taskName: "排队任务",
                        priority: "BACKGROUND",
                        state: "QUEUED",
                        message: "排队等待",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T01:00:00Z"
                    }
                ],
                [
                    {
                        triggerId: "trigger-1",
                        triggerName: "监听一",
                        targetTaskId: "task-2",
                        targetTaskName: "任务二",
                        priority: "NORMAL",
                        state: "IDLE",
                        message: "等待条件"
                    }
                ],
                "2026-11-16T01:00:01Z"
            );
            const unchanged = buffer.ingest(
                [
                    {
                        runId: "run-1",
                        taskId: "task-1",
                        taskName: "任务一",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "正在运行",
                        completedSteps: 1,
                        totalSteps: 3,
                        updatedAt: "2026-11-16T01:00:02Z"
                    },
                    {
                        runId: "queue-1",
                        taskId: "task-q",
                        taskName: "排队任务",
                        priority: "BACKGROUND",
                        state: "QUEUED",
                        message: "排队等待",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T01:00:02Z"
                    }
                ],
                [],
                [
                    {
                        triggerId: "trigger-1",
                        triggerName: "监听一",
                        targetTaskId: "task-2",
                        targetTaskName: "任务二",
                        priority: "NORMAL",
                        state: "IDLE",
                        message: "等待条件"
                    }
                ],
                "2026-11-16T01:00:02Z"
            );
            const messageChanged = buffer.ingest(
                [
                    {
                        runId: "run-1",
                        taskId: "task-1",
                        taskName: "任务一",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "处理中",
                        completedSteps: 1,
                        totalSteps: 3,
                        updatedAt: "2026-11-16T01:00:03Z"
                    },
                    {
                        runId: "queue-1",
                        taskId: "task-q",
                        taskName: "排队任务",
                        priority: "BACKGROUND",
                        state: "QUEUED",
                        message: "排队等待",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T01:00:03Z"
                    }
                ],
                [],
                [
                    {
                        triggerId: "trigger-1",
                        triggerName: "监听一",
                        targetTaskId: "task-2",
                        targetTaskName: "任务二",
                        priority: "NORMAL",
                        state: "IDLE",
                        message: "等待条件"
                    }
                ],
                "2026-11-16T01:00:03Z"
            );
            const progressChanged = buffer.ingest(
                [
                    {
                        runId: "run-1",
                        taskId: "task-1",
                        taskName: "任务一",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "处理中",
                        completedSteps: 2,
                        totalSteps: 3,
                        updatedAt: "2026-11-16T01:00:04Z"
                    },
                    {
                        runId: "queue-1",
                        taskId: "task-q",
                        taskName: "排队任务",
                        priority: "BACKGROUND",
                        state: "QUEUED",
                        message: "排队等待",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T01:00:04Z"
                    }
                ],
                [],
                [
                    {
                        triggerId: "trigger-1",
                        triggerName: "监听一",
                        targetTaskId: "task-2",
                        targetTaskName: "任务二",
                        priority: "NORMAL",
                        state: "IDLE",
                        message: "等待条件"
                    }
                ],
                "2026-11-16T01:00:04Z"
            );
            const triggerChanged = buffer.ingest(
                [
                    {
                        runId: "run-1",
                        taskId: "task-1",
                        taskName: "任务一",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "处理中",
                        completedSteps: 2,
                        totalSteps: 3,
                        updatedAt: "2026-11-16T01:00:05Z"
                    },
                    {
                        runId: "queue-1",
                        taskId: "task-q",
                        taskName: "排队任务",
                        priority: "BACKGROUND",
                        state: "QUEUED",
                        message: "排队等待",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T01:00:05Z"
                    }
                ],
                [],
                [
                    {
                        triggerId: "trigger-1",
                        triggerName: "监听一",
                        targetTaskId: "task-2",
                        targetTaskName: "任务二",
                        priority: "NORMAL",
                        state: "ERROR",
                        message: "监听失败"
                    }
                ],
                "2026-11-16T01:00:05Z"
            );
            const entries = buffer.entries();
            return {
                counts: [
                    first,
                    unchanged,
                    messageChanged,
                    progressChanged,
                    triggerChanged
                ],
                length: entries.length,
                uniqueIds: new Set(entries.map((entry) => entry.id)).size,
                progressEntry: entries.find(
                    (entry) => entry.completedSteps === 2
                ),
                last: entries[entries.length - 1]
            };
        })()
        """
    )

    assert result["counts"] == [3, 0, 1, 1, 1]
    assert result["length"] == 6
    assert result["uniqueIds"] == 6
    assert result["progressEntry"]["completedSteps"] == 2
    assert result["progressEntry"]["totalSteps"] == 3
    assert result["last"]["kind"] == "trigger"
    assert result["last"]["state"] == "ERROR"
    assert result["last"]["taskName"] == "任务二"
    assert result["last"]["message"] == "监听一：监听失败"


def test_trigger_logs_keep_target_task_and_listener_messages() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const buffer = model.createLogBuffer(10);
            const added = buffer.ingest(
                [],
                [],
                [
                    {
                        triggerId: "food-trigger",
                        triggerName: "饥饿监听",
                        targetTaskId: "task-eat",
                        targetTaskName: "自动进食",
                        priority: "NORMAL",
                        state: "IDLE",
                        message: "等待饱食度"
                    },
                    {
                        triggerId: "inventory-trigger",
                        triggerName: "背包监听",
                        targetTaskId: "task-eat",
                        targetTaskName: "自动进食",
                        priority: "NORMAL",
                        state: "ERROR",
                        message: "读取背包失败"
                    },
                    {
                        triggerId: "cache-trigger",
                        triggerName: "缓存监听",
                        targetTaskId: "task-cache",
                        priority: "BACKGROUND",
                        state: "COOLDOWN",
                        message: ""
                    }
                ],
                "2026-11-16T05:00:00Z"
            );
            return {
                added,
                entries: buffer.entries().map((entry) => ({
                    id: entry.id,
                    taskName: entry.taskName,
                    state: entry.state,
                    message: entry.message
                }))
            };
        })()
        """
    )

    assert result["added"] == 3
    entries = result["entries"]
    assert [entry["taskName"] for entry in entries] == [
        "自动进食",
        "自动进食",
        "缓存监听",
    ]
    assert entries[0]["message"] == "饥饿监听：等待饱食度"
    assert entries[1]["message"] == "背包监听：读取背包失败"
    assert entries[2]["message"] == "缓存监听：冷却中"
    assert len({entry["id"] for entry in entries}) == 3


def test_log_buffer_keeps_only_the_latest_limit_entries() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const buffer = model.createLogBuffer(2);
            const first = buffer.ingest(
                [
                    {
                        runId: "run-1",
                        taskName: "任务一",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行一",
                        completedSteps: 0,
                        totalSteps: 1
                    },
                    {
                        runId: "run-2",
                        taskName: "任务二",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行二",
                        completedSteps: 0,
                        totalSteps: 1
                    },
                    {
                        runId: "run-3",
                        taskName: "任务三",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行三",
                        completedSteps: 0,
                        totalSteps: 1
                    }
                ],
                [],
                [],
                "2026-11-16T02:00:00Z"
            );
            const afterFirst = buffer.entries();
            const second = buffer.ingest(
                [
                    {
                        runId: "run-1",
                        taskName: "任务一",
                        priority: "NORMAL",
                        state: "WAITING",
                        message: "等待一",
                        completedSteps: 0,
                        totalSteps: 1
                    },
                    {
                        runId: "run-2",
                        taskName: "任务二",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行二",
                        completedSteps: 0,
                        totalSteps: 1
                    },
                    {
                        runId: "run-3",
                        taskName: "任务三",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行三",
                        completedSteps: 0,
                        totalSteps: 1
                    }
                ],
                [],
                [],
                "2026-11-16T02:00:01Z"
            );
            const afterSecond = buffer.entries();
            return {
                counts: [first, second],
                firstTasks: afterFirst.map((entry) => entry.taskName),
                secondTasks: afterSecond.map((entry) => entry.taskName),
                secondStates: afterSecond.map((entry) => entry.state)
            };
        })()
        """
    )

    assert result["counts"] == [3, 1]
    assert result["firstTasks"] == ["任务二", "任务三"]
    assert result["secondTasks"] == ["任务三", "任务一"]
    assert result["secondStates"] == ["RUNNING", "WAITING"]


def test_clear_removes_entries_but_keeps_the_change_baseline() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const buffer = model.createLogBuffer(10);
            buffer.ingest(
                [
                    {
                        runId: "run-clear",
                        taskName: "清空任务",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行中",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T03:00:00Z"
                    }
                ],
                [],
                [],
                "2026-11-16T03:00:00Z"
            );
            buffer.clear();
            const clearedLength = buffer.entries().length;
            const sameAfterClear = buffer.ingest(
                [
                    {
                        runId: "run-clear",
                        taskName: "清空任务",
                        priority: "NORMAL",
                        state: "RUNNING",
                        message: "运行中",
                        completedSteps: 0,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T03:00:01Z"
                    }
                ],
                [],
                [],
                "2026-11-16T03:00:01Z"
            );
            const afterSameLength = buffer.entries().length;
            const changed = buffer.ingest(
                [
                    {
                        runId: "run-clear",
                        taskName: "清空任务",
                        priority: "NORMAL",
                        state: "SUCCEEDED",
                        message: "已完成",
                        completedSteps: 2,
                        totalSteps: 2,
                        updatedAt: "2026-11-16T03:00:02Z"
                    }
                ],
                [],
                [],
                "2026-11-16T03:00:02Z"
            );
            const finalEntries = buffer.entries();
            return {
                clearedLength,
                sameAfterClear,
                afterSameLength,
                changed,
                finalLength: finalEntries.length,
                finalState: finalEntries[0].state
            };
        })()
        """
    )

    assert result["clearedLength"] == 0
    assert result["sameAfterClear"] == 0
    assert result["afterSameLength"] == 0
    assert result["changed"] == 1
    assert result["finalLength"] == 1
    assert result["finalState"] == "SUCCEEDED"


def test_export_text_uses_chinese_headers_labels_and_progress() -> None:
    result = _run_model(
        """
        (() => {
            const model = window.StowlingTaskMonitorModel;
            const buffer = model.createLogBuffer(10);
            buffer.ingest(
                [
                    {
                        runId: "run-export",
                        taskId: "task-navigation",
                        taskName: "导航任务",
                        priority: "URGENT",
                        state: "INTERRUPTION_FAILED",
                        message: "导航失败\\n请检查",
                        completedSteps: 2,
                        totalSteps: 4
                    }
                ],
                [],
                [
                    {
                        triggerId: "trigger-export",
                        triggerName: "饥饿监听",
                        targetTaskId: "task-eat",
                        targetTaskName: "自动进食",
                        priority: "BACKGROUND",
                        state: "ERROR",
                        message: "读取饱食度失败"
                    }
                ],
                "2026-11-16T04:00:00Z"
            );
            return {
                text: buffer.exportText()
            };
        })()
        """
    )

    lines = result["text"].splitlines()
    assert lines[0] == "时间\t类型\t任务\t状态\t优先级\t消息\t进度"
    assert len(lines) == 3
    assert "2026-11-16T04:00:00Z" in lines[1]
    assert "\t运行\t" in lines[1]
    assert "导航任务" in lines[1]
    assert "中断失败（活动）" in lines[1]
    assert "紧急" in lines[1]
    assert "导航失败 请检查" in lines[1]
    assert "2 / 4 步" in lines[1]
    trigger_columns = lines[2].split("\t")
    assert "\t监听\t" in lines[2]
    assert trigger_columns[2] == "自动进食"
    assert trigger_columns[3] == "监听异常"
    assert trigger_columns[4] == "后台"
    assert trigger_columns[5] == "饥饿监听：读取饱食度失败"
    assert lines[2].endswith("—")
