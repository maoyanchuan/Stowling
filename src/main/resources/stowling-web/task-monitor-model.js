(() => {
    "use strict";

    const ACTIVE_RUN_STATES = Object.freeze([
        "RUNNING",
        "WAITING",
        "INTERRUPTING",
        "INTERRUPTION_FAILED",
        "QUEUED"
    ]);
    const PRIORITY_RANK = Object.freeze({
        URGENT: 0,
        NORMAL: 1,
        BACKGROUND: 2
    });
    const RUN_STATE_LABELS = Object.freeze({
        RUNNING: "运行中",
        WAITING: "等待中",
        INTERRUPTING: "正在中断",
        INTERRUPTION_FAILED: "中断失败（活动）",
        QUEUED: "排队中",
        SUCCEEDED: "已完成",
        FAILED: "失败",
        SKIPPED: "已跳过",
        PREEMPTED: "已中断",
        CANCELLED: "已取消"
    });
    const TRIGGER_STATE_LABELS = Object.freeze({
        IDLE: "监听空闲",
        RUNNING: "已触发",
        COOLDOWN: "冷却中",
        ERROR: "监听异常"
    });
    const TRIGGER_STATE_RANK = Object.freeze({
        ERROR: 0,
        RUNNING: 1,
        COOLDOWN: 2,
        IDLE: 3
    });
    const PRIORITY_LABELS = Object.freeze({
        URGENT: "紧急",
        NORMAL: "普通",
        BACKGROUND: "后台"
    });
    const DIAGNOSTIC_LABELS = Object.freeze({
        CALL: "接口调用", RETURN: "接口返回", WAIT: "等待确认", RESULT: "步骤结果",
        STEP: "步骤开始", ERROR: "异常", TIMEOUT: "超时", RESYNC: "重新读取",
        INVENTORY: "背包核对", CONDITION: "条件判断", LOOP: "下一批次",
        STOP: "停止动作", STATE: "任务状态", DECISION: "处理决策", ANOMALY: "异常记录"
    });

    /**
     * @param {unknown} value
     * @returns {Array<object>}
     */
    function asObjects(value) {
        const result = [];
        if (!Array.isArray(value)) {
            return result;
        }
        for (const item of value) {
            if (item !== null && typeof item === "object") {
                result.push(item);
            }
        }
        return result;
    }

    /**
     * @param {unknown} value
     * @param {string} [fallback]
     * @returns {string}
     */
    function asText(value, fallback = "") {
        if (value === null || value === undefined) {
            return fallback;
        }
        const text = String(value).trim();
        return text || fallback;
    }

    /**
     * @param {unknown} value
     * @returns {number|null}
     */
    function finiteNumber(value) {
        if (value === null || value === undefined || value === "") {
            return null;
        }
        const number = Number(value);
        return Number.isFinite(number) ? number : null;
    }

    /**
     * @param {object} snapshot
     * @param {number} index
     * @param {string} prefix
     * @returns {string}
     */
    function runIdentity(snapshot, index, prefix) {
        return asText(snapshot.runId) || `__${prefix}_run_${index}`;
    }

    /**
     * @param {object} snapshot
     * @param {number} index
     * @returns {string}
     */
    function triggerIdentity(snapshot, index) {
        return asText(snapshot.triggerId) || `__trigger_${index}`;
    }

    /**
     * @param {string} priority
     * @returns {number}
     */
    function priorityRank(priority) {
        if (Object.prototype.hasOwnProperty.call(PRIORITY_RANK, priority)) {
            return PRIORITY_RANK[priority];
        }
        return Object.keys(PRIORITY_RANK).length;
    }

    /**
     * @param {string} state
     * @returns {number}
     */
    function triggerStateRank(state) {
        if (Object.prototype.hasOwnProperty.call(TRIGGER_STATE_RANK, state)) {
            return TRIGGER_STATE_RANK[state];
        }
        return Object.keys(TRIGGER_STATE_RANK).length;
    }

    /**
     * @param {Array<object>} runs
     * @param {Array<object>} queue
     * @returns {Array<object>}
     */
    function collectRunRecords(runs, queue) {
        const records = new Map();
        const queuedOrder = new Map();
        const queuedSnapshots = asObjects(queue);

        for (let index = 0; index < queuedSnapshots.length; index += 1) {
            const snapshot = queuedSnapshots[index];
            const state = asText(snapshot.state, "QUEUED");
            if (state !== "QUEUED") {
                continue;
            }
            const runId = runIdentity(snapshot, index, "queue");
            if (!queuedOrder.has(runId)) {
                queuedOrder.set(runId, index);
            }
            if (!records.has(runId)) {
                records.set(runId, {
                    runId,
                    snapshot,
                    queueIndex: index,
                    runIndex: null
                });
            }
        }

        const runSnapshots = asObjects(runs);
        for (let index = 0; index < runSnapshots.length; index += 1) {
            const snapshot = runSnapshots[index];
            const state = asText(snapshot.state);
            if (!ACTIVE_RUN_STATES.includes(state)) {
                continue;
            }
            const runId = runIdentity(snapshot, index, "runs");
            const queueIndex = queuedOrder.has(runId)
                ? queuedOrder.get(runId)
                : null;
            const record = records.get(runId);
            if (!record) {
                records.set(runId, {
                    runId,
                    snapshot,
                    queueIndex,
                    runIndex: index
                });
            } else if (state !== "QUEUED") {
                record.snapshot = snapshot;
                record.queueIndex = null;
                record.runIndex = index;
            }
        }

        return Array.from(records.values());
    }

    /**
     * @param {object} left
     * @param {object} right
     * @returns {number}
     */
    function compareRunRecords(left, right) {
        const leftQueueOrder = left.queueIndex === null ? -1 : left.queueIndex;
        const rightQueueOrder = right.queueIndex === null ? -1 : right.queueIndex;
        if (leftQueueOrder !== rightQueueOrder) {
            return leftQueueOrder - rightQueueOrder;
        }
        const leftRunOrder = left.runIndex === null ? -1 : left.runIndex;
        const rightRunOrder = right.runIndex === null ? -1 : right.runIndex;
        return leftRunOrder - rightRunOrder;
    }

    /**
     * @param {object} record
     * @returns {object}
     */
    function runEntry(record) {
        const run = record.snapshot;
        return {
            key: `run:${record.runId}`,
            kind: "run",
            taskId: asText(run.taskId),
            taskName: asText(run.taskName, "未命名任务"),
            priority: asText(run.priority, "NORMAL"),
            state: asText(run.state),
            message: asText(run.message),
            run
        };
    }

    /**
     * @param {Array<object>} triggers
     * @returns {Array<object>}
     */
    function collectTriggerGroups(triggers) {
        const seen = new Set();
        const groups = new Map();
        const snapshots = asObjects(triggers);

        for (let index = 0; index < snapshots.length; index += 1) {
            const snapshot = snapshots[index];
            const triggerId = triggerIdentity(snapshot, index);
            if (seen.has(triggerId)) {
                continue;
            }
            seen.add(triggerId);
            const targetTaskId = asText(snapshot.targetTaskId)
                || `__target_${triggerId}`;
            let group = groups.get(targetTaskId);
            if (!group) {
                group = {
                    targetTaskId,
                    snapshots: []
                };
                groups.set(targetTaskId, group);
            }
            group.snapshots.push(snapshot);
        }

        return Array.from(groups.values());
    }

    /**
     * @param {Array<object>} snapshots
     * @returns {string}
     */
    function strongestPriority(snapshots) {
        let selected = "";
        for (const snapshot of snapshots) {
            const candidate = asText(snapshot.priority);
            if (!candidate) {
                continue;
            }
            if (!selected
                || priorityRank(candidate) < priorityRank(selected)) {
                selected = candidate;
            }
        }
        return selected || "NORMAL";
    }

    /**
     * @param {Array<object>} snapshots
     * @returns {string}
     */
    function aggregateTriggerState(snapshots) {
        let selected = "";
        for (const snapshot of snapshots) {
            const candidate = asText(snapshot.state);
            if (!candidate) {
                continue;
            }
            if (!selected
                || triggerStateRank(candidate)
                    < triggerStateRank(selected)) {
                selected = candidate;
            }
        }
        return selected || "IDLE";
    }

    /**
     * @param {Array<object>} snapshots
     * @returns {string}
     */
    function triggerMessages(snapshots) {
        const messages = [];
        for (const snapshot of snapshots) {
            const name = asText(snapshot.triggerName);
            const message = asText(snapshot.message);
            const state = asText(snapshot.state, "IDLE");
            const text = message || stateLabel("trigger", state);
            messages.push(name ? `${name}：${text}` : text);
        }
        return messages.join("；");
    }

    /**
     * @param {object} group
     * @returns {object}
     */
    function triggerEntry(group) {
        let taskName = "";
        let triggerName = "";
        for (const snapshot of group.snapshots) {
            if (!taskName) {
                taskName = asText(snapshot.targetTaskName);
            }
            if (!triggerName) {
                triggerName = asText(snapshot.triggerName);
            }
        }
        return {
            key: `trigger:${group.targetTaskId}`,
            kind: "trigger",
            taskId: group.targetTaskId,
            taskName: taskName || triggerName || "监听任务",
            priority: strongestPriority(group.snapshots),
            state: aggregateTriggerState(group.snapshots),
            message: triggerMessages(group.snapshots),
            triggers: group.snapshots.slice()
        };
    }

    /**
     * @param {object} left
     * @param {object} right
     * @returns {number}
     */
    function compareCandidates(left, right) {
        const kindDifference = left.kindOrder - right.kindOrder;
        if (kindDifference !== 0) {
            return kindDifference;
        }
        if (left.kindOrder === 0) {
            return left.order - right.order;
        }
        const priorityDifference = priorityRank(left.entry.priority)
            - priorityRank(right.entry.priority);
        if (priorityDifference !== 0) {
            return priorityDifference;
        }
        return left.order - right.order;
    }

    /**
     * @param {Array<object>} [runs]
     * @param {Array<object>} [queue]
     * @param {Array<object>} [triggers]
     * @returns {Array<object>}
     */
    function queueEntries(runs = [], queue = [], triggers = []) {
        const runRecords = collectRunRecords(runs, queue);
        runRecords.sort(compareRunRecords);
        const candidates = [];

        for (let index = 0; index < runRecords.length; index += 1) {
            candidates.push({
                entry: runEntry(runRecords[index]),
                kindOrder: 0,
                order: index
            });
        }

        const triggerGroups = collectTriggerGroups(triggers);
        for (let index = 0; index < triggerGroups.length; index += 1) {
            candidates.push({
                entry: triggerEntry(triggerGroups[index]),
                kindOrder: 1,
                order: index
            });
        }

        candidates.sort(compareCandidates);
        const entries = [];
        for (const candidate of candidates) {
            entries.push(candidate.entry);
        }
        return entries;
    }

    /**
     * @param {unknown} value
     * @returns {number}
     */
    function normalizeLimit(value) {
        const number = Math.floor(Number(value));
        return Number.isFinite(number) && number >= 0 ? number : 200;
    }

    /**
     * @param {Array<object>} runs
     * @param {Array<object>} queue
     * @returns {Array<object>}
     */
    function collectRunSnapshots(runs, queue) {
        const result = [];
        const seen = new Set();
        const runSnapshots = asObjects(runs);

        for (let index = 0; index < runSnapshots.length; index += 1) {
            const snapshot = runSnapshots[index];
            const runId = runIdentity(snapshot, index, "runs");
            if (seen.has(runId)) {
                continue;
            }
            seen.add(runId);
            result.push({ runId, snapshot });
        }

        const queuedSnapshots = asObjects(queue);
        for (let index = 0; index < queuedSnapshots.length; index += 1) {
            const snapshot = queuedSnapshots[index];
            const state = asText(snapshot.state, "QUEUED");
            if (state !== "QUEUED") {
                continue;
            }
            const runId = runIdentity(snapshot, index, "queue");
            if (seen.has(runId)) {
                continue;
            }
            seen.add(runId);
            result.push({ runId, snapshot });
        }

        return result;
    }

    /**
     * @param {Array<object>} triggers
     * @returns {Array<object>}
     */
    function collectTriggerSnapshots(triggers) {
        const result = [];
        const seen = new Set();
        const snapshots = asObjects(triggers);

        for (let index = 0; index < snapshots.length; index += 1) {
            const snapshot = snapshots[index];
            const triggerId = triggerIdentity(snapshot, index);
            if (seen.has(triggerId)) {
                continue;
            }
            seen.add(triggerId);
            result.push({ triggerId, snapshot });
        }

        return result;
    }

    /**
     * @param {object} run
     * @returns {string}
     */
    function runFingerprint(run) {
        return JSON.stringify([
            asText(run.state),
            asText(run.message),
            finiteNumber(run.completedSteps),
            finiteNumber(run.totalSteps)
        ]);
    }

    /**
     * @param {object} trigger
     * @returns {string}
     */
    function triggerFingerprint(trigger) {
        return JSON.stringify([
            asText(trigger.state),
            asText(trigger.message)
        ]);
    }

    /**
     * @param {string} kind
     * @param {string} state
     * @returns {string}
     */
    function stateLabel(kind, state) {
        if (kind === "scan") {
            return {SUCCEEDED: "成功", PARTIAL: "部分跳过", FAILED: "失败"}[state] || state;
        }
        const labels = kind === "trigger"
            ? TRIGGER_STATE_LABELS
            : RUN_STATE_LABELS;
        return labels[state] || asText(state, "未知");
    }

    /**
     * @param {string} priority
     * @returns {string}
     */
    function priorityLabel(priority) {
        return PRIORITY_LABELS[priority] || asText(priority, "未知");
    }

    /**
     * @param {string} kind
     * @returns {string}
     */
    function kindLabel(kind) {
        if (kind === "scan") return "扫描";
        return kind === "trigger" ? "监听" : "运行";
    }

    /**
     * @param {unknown} value
     * @returns {string}
     */
    function sanitizeCell(value) {
        return asText(value).replace(/[\t\r\n]+/g, " ");
    }

    /**
     * @param {object} entry
     * @returns {string}
     */
    function progressLabel(entry) {
        const completed = finiteNumber(entry.completedSteps);
        const total = finiteNumber(entry.totalSteps);
        if (completed !== null && total !== null) {
            return `${completed} / ${total} 步`;
        }
        if (completed !== null) {
            return `${completed} 步`;
        }
        return "—";
    }

    // While the area is being scanned its container count is still unknown.
    function refreshProgress(run) {
        if (run.state !== "RUNNING" && run.state !== "WAITING") return null;
        const match = /^刷新「(.+)」(?: (\d+)\/(\d+))?$/.exec(asText(run.message));
        if (!match) return null;
        return {
            title: "刷新" + match[1],
            done: Number(match[2] || 0),
            total: Number(match[3] || 0)
        };
    }

    function restockProgress(run) {
        if (run.state !== "RUNNING" && run.state !== "WAITING") return null;
        const raw = asText(run.message);
        if (!raw) return null;
        const roundMatch = /^(.*?)\s*·\s*本轮\s*(\d+)\/(\d+)\s*盒$/.exec(raw);
        if (roundMatch) {
            const done = Number(roundMatch[2]);
            const total = Number(roundMatch[3]);
            if (total > 0) {
                return {
                    done: Math.min(done, total),
                    total,
                    label: `${done}/${total} 盒`,
                    detail: roundMatch[1].trim()
                };
            }
        }
        const chestMatch = /^(.*?)\s*·\s*(\d+)\/(\d+)\s*箱$/.exec(raw);
        if (chestMatch) {
            const done = Number(chestMatch[2]);
            const total = Number(chestMatch[3]);
            if (total > 0) {
                return {
                    done: Math.min(done, total),
                    total,
                    label: `${done}/${total} 箱`,
                    detail: chestMatch[1].trim()
                };
            }
        }
        return null;
    }

    /**
     * @param {number} [limit]
     * @returns {object}
     */
    function createLogBuffer(limit = 200) {
        const maximum = normalizeLimit(limit);
        const baseline = new Map();
        const records = [];
        let serial = 0;
        let lastHistory = null;

        /**
         * @param {string} left
         * @param {string} right
         * @returns {number}
         */
        function compareTimes(left, right) {
            const leftMs = Date.parse(left);
            const rightMs = Date.parse(right);
            if (Number.isFinite(leftMs) && Number.isFinite(rightMs) && leftMs !== rightMs) {
                return leftMs - rightMs;
            }
            return asText(left).localeCompare(asText(right));
        }

        /**
         * @param {object} snapshot
         * @param {string} fallback
         * @returns {string}
         */
        function snapshotTime(snapshot, fallback) {
            return asText(snapshot.updatedAt) || asText(snapshot.startedAt) || fallback;
        }

        /**
         * @param {object} entry
         * @returns {void}
         */
        function append(entry) {
            records.push(entry);
            records.sort((left, right) => compareTimes(left.time, right.time));
            if (records.length > maximum) {
                records.splice(0, records.length - maximum);
            }
        }

        /**
         * @param {string} runId
         * @param {object} run
         * @param {string} time
         * @returns {object}
         */
        function makeRunEntry(runId, run, time) {
            serial += 1;
            const entry = {
                id: `run:${runId}:${serial}`,
                runId,
                time,
                kind: "run",
                taskName: asText(run.taskName, "未命名任务"),
                priority: asText(run.priority, "NORMAL"),
                state: asText(run.state),
                message: asText(run.message)
            };
            const completedSteps = finiteNumber(run.completedSteps);
            const totalSteps = finiteNumber(run.totalSteps);
            if (completedSteps !== null) {
                entry.completedSteps = completedSteps;
            }
            if (totalSteps !== null) {
                entry.totalSteps = totalSteps;
            }
            return entry;
        }

        /**
         * @param {string} triggerId
         * @param {object} trigger
         * @param {string} time
         * @returns {object}
         */
        function makeTriggerEntry(triggerId, trigger, time) {
            serial += 1;
            const triggerName = asText(trigger.triggerName);
            const state = asText(trigger.state);
            const message = asText(trigger.message)
                || stateLabel("trigger", state || "IDLE");
            return {
                id: `trigger:${triggerId}:${serial}`,
                time,
                kind: "trigger",
                taskName: asText(
                    trigger.targetTaskName,
                    triggerName || "后台触发器"
                ),
                priority: asText(trigger.priority, "NORMAL"),
                state,
                message: triggerName ? `${triggerName}：${message}` : message
            };
        }

        /**
         * @param {Array<object>} [runs]
         * @param {Array<object>} [queue]
         * @param {Array<object>} [triggers]
         * @param {string} [observedAt]
         * @returns {number}
         */
        function ingest(
            runs = [],
            queue = [],
            triggers = [],
            observedAt = ""
        ) {
            const time = asText(observedAt) || new Date().toISOString();
            let added = 0;
            const runSnapshots = collectRunSnapshots(runs, queue);
            for (const item of runSnapshots) {
                const key = `run:${item.runId}`;
                const fingerprint = runFingerprint(item.snapshot);
                if (baseline.get(key) === fingerprint) {
                    continue;
                }
                baseline.set(key, fingerprint);
                // The live meter owns this row. Only exceptions and results go into history.
                if (refreshProgress(item.snapshot)) continue;
                const restockTick = restockProgress(item.snapshot);
                if (restockTick) {
                    const phaseKey = `restock-phase:${item.runId}`;
                    const phaseText = progressMessage(item.snapshot);
                    if (phaseText && baseline.get(phaseKey) === `${item.snapshot.state}:${phaseText}`) {
                        continue;
                    }
                    baseline.set(phaseKey, `${item.snapshot.state}:${phaseText}`);
                }
                append(makeRunEntry(
                    item.runId,
                    item.snapshot,
                    snapshotTime(item.snapshot, time)
                ));
                added += 1;
            }

            const triggerSnapshots = collectTriggerSnapshots(triggers);
            for (const item of triggerSnapshots) {
                const key = `trigger:${item.triggerId}`;
                const fingerprint = triggerFingerprint(item.snapshot);
                if (baseline.get(key) === fingerprint) {
                    continue;
                }
                baseline.set(key, fingerprint);
                append(makeTriggerEntry(
                    item.triggerId,
                    item.snapshot,
                    time
                ));
                added += 1;
            }
            return added;
        }

        /**
         * @returns {Array<object>}
         */
        function readEntries() {
            const result = [];
            for (const entry of records) {
                const copy = {
                    id: entry.id,
                    time: entry.time,
                    kind: entry.kind,
                    taskName: entry.taskName,
                    priority: entry.priority,
                    state: entry.state,
                    message: entry.message
                };
                if (entry.activityKind) copy.activityKind = entry.activityKind;
                if (entry.runId) copy.runId = entry.runId;
                if (entry.scanId) {
                    copy.scanId = entry.scanId;
                    copy.operation = entry.operation;
                }
                if (entry.completedSteps !== undefined) {
                    copy.completedSteps = entry.completedSteps;
                }
                if (entry.totalSteps !== undefined) {
                    copy.totalSteps = entry.totalSteps;
                }
                result.push(copy);
            }
            return result;
        }

        /**
         * @returns {void}
         */
        function clearEntries() {
            lastHistory = null;
            // Keep the baseline so unchanged snapshots cannot replay cleared rows.
            records.length = 0;
        }

        // A complete window includes empty responses after another tab clears the log.
        // Equal consecutive deliveries are distinct events, even in the same tick.
        function syncActivity(activity, history) {
            const last = activity.at(-1);
            const revision = JSON.stringify([activity.length, last?.id, last?.time, history.session,
                history.scans.map(scan => scan.id)]);
            if (lastHistory === revision) return false;
            lastHistory = revision;
            records.length = 0;
            baseline.clear();
            for (const entry of activity.slice(-maximum)) {
                records.push({ id: "activity:" + entry.id, kind: "run", activityKind: entry.kind,
                    runId: entry.runId, taskName: entry.taskName, time: entry.time,
                    state: entry.state, message: asText(entry.message) });
            }
            ingestScans(history);
            return true;
        }

        /** @param {object} history @returns {number} */
        function ingestScans(history) {
            let added = 0;
            for (const scan of asObjects(history.scans)) {
                const key = `scan:${history.session}:${scan.id}`;
                if (baseline.has(key)) continue;
                baseline.set(key, "recorded");
                append({id: key, scanId: scan.id, operation: scan.operation,
                    time: asText(scan.finishedAt), kind: "scan", taskName: "分类区扫描",
                    priority: "NORMAL", state: asText(scan.state), message: asText(scan.message)});
                added += 1;
            }
            return added;
        }

        /**
         * @returns {string}
         */
        function exportText() {
            const lines = [
                "时间\t类型\t任务\t状态\t优先级\t消息\t进度"
            ];
            for (const entry of records) {
                lines.push([
                    sanitizeCell(entry.time),
                    kindLabel(entry.kind),
                    sanitizeCell(entry.taskName),
                    stateLabel(entry.kind, entry.state),
                    priorityLabel(entry.priority),
                    sanitizeCell(entry.message),
                    progressLabel(entry)
                ].join("\t"));
            }
            return lines.join("\n");
        }

        return Object.freeze({
            ingest,
            syncActivity,
            ingestScans,
            entries: readEntries,
            clear: clearEntries,
            exportText
        });
    }

    /**
     * @param {object} event
     * @returns {string}
     */
    function diagnosticMessage(event) {
        return `${event.phase === "CLEANUP" ? "收尾" : "执行"} · 第 ${event.step || "—"} 步`
            + ` · ${event.module}\n${readableDetails(event.details)}`
            + (event.elapsedMillis ? `；已等待 ${event.elapsedMillis / 1000} 秒` : "")
            + (event.repeated ? `；省略相同轮询 ${event.repeated} 次` : "");
    }

    /**
     * @param {unknown} details
     * @returns {string}
     */
    function readableDetails(details) {
        return asText(details).replace(/;\s*(collected|managed)=\{([^}]*)\}/g,
            (_match, kind, contents) => {
                const counts = Array.from(contents.matchAll(/=(\d+)(?=, |$)/g),
                    (match) => Number(match[1]));
                const label = kind === "managed" ? "任务背包" : "已拾取";
                return `；${label}：${counts.reduce((sum, count) => sum + count, 0)} 件`
                    + `（${counts.length} 项）`;
            }).replace(/#([a-f0-9]{8})[a-f0-9]{56}/g, "#$1");
    }

    // Progress is a display-only summary. Keep the original message for reports and task details.
    function progressMessage(run) {
        const raw = asText(run.message);
        if (["START", "STAGE", "PAUSE", "RESUME"].includes(run.activityKind)) return raw;
        if (run.activityKind === "RESULT" && run.state === "SUCCEEDED") {
            if (raw.startsWith("已到达 ")) return raw;
            const organized = raw.match(/已整理 \d+ 个箱子/);
            if (organized) return organized[0];
        }
        if (run.state === "QUEUED" || raw === RUN_STATE_LABELS[run.state]) return "";
        if (run.state === "INTERRUPTION_FAILED") return "队列已暂停，请检查收尾情况";
        const refreshResult = raw.match(/^((?:已取消，)?已刷新 \d+ 个容器)，跳过 (\d+) 个区域、(\d+) 个容器/);
        if (refreshResult) {
            const skipped = [];
            if (+refreshResult[2]) skipped.push(refreshResult[2] + " 个区域");
            if (+refreshResult[3]) skipped.push(refreshResult[3] + " 个容器");
            return refreshResult[1] + "，跳过 " + skipped.join("、");
        }
        const summary = raw.match(/已分 (\d+) 件，异常 (\d+) 条/);
        if (summary) {
            const parts = ["已分 " + summary[1] + " 件"];
            if (+summary[2]) parts.push("异常 " + summary[2] + " 条");
            if (/待核实|未核对|未处理来源物品|背包账面余货|未确认/.test(raw)) parts.push("有物品待核对");
            else if (run.state === "FAILED") parts.push(/空间不足|没有可用空间/.test(raw) ? "空间不足" : "请查看日志");
            else if (raw.includes("已退回待分类区")) parts.push("部分已退回");
            return parts.join("，");
        }
        const restocked = raw.match(/已补 \d+ 件/);
        if (restocked && run.state === "SUCCEEDED") return restocked[0];
        let cleanedRaw = raw;
        if (run.state === "RUNNING" || run.state === "WAITING") {
            cleanedRaw = cleanedRaw
                .replace(/\s*·\s*本轮\s*\d+\/\d+\s*盒$/, "")
                .replace(/\s*·\s*\d+\/\d+\s*箱$/, "")
                .trim();
        }
        const message = cleanedRaw.replace(/^第 [\d.]+ 步（[^）]+）\s*(?:执行失败)?[：:]?\s*/, "")
            .replace(/^等待安全节点进食.*$/, "准备进食")
            .replace(/^进食已结束，从安全节点恢复.*$/, "进食结束后继续任务")
            .replace(/^.*已暂停：正在进食$/, "正在进食")
            .replace(/^补货已到进食安全节点$/, "准备进食")
            .replace(/^(?:正在批量)?(取出|存入)(?:\s*\{.*|$)/, "正在$1物品")
            .replace(/^(借出|拆装)潜影盒 .*/, "正在$1潜影盒")
            .replace(/^等待容器打开.*/, "等待开箱")
            .replace(/^正在前往未加载区块 .*/, "正在前往未加载区域")
            .replace(/^盘点完成，准备认领本轮分类货$/, "准备分类")
            .replace(/^等待(?:批量存取|容器槽位|箱内移动)同步$|^立即读取原容器服务器快照.*/, "正在核对箱内物品")
            .replace(/回执/g, "结果")
            .replace(/(?:，?(?:操作)?位置|到)?\s*(?:BlockPosition|AreaBounds)\[[^\]]*\]/g, "")
            .replace(/[（(]?-?\d+\s*[,，]\s*-?\d+\s*[,，]\s*-?\d+[）)]?/g, "")
            .trim();
        if (/未确认|待核实|待核对/.test(message) && run.state === "FAILED") return "请核对操作结果";
        if (/^正在/.test(message) && !/接口|模块|[{}\[\]=]/.test(message)) {
            return message.length > 44 ? message.slice(0, 43) + "…" : message;
        }
        // Use a short player-facing clause, never a raw operation, item ID or argument list.
        const parts = message.split(/[，,；;。\n]/).map(part => part.trim())
            .filter(part => /[\u4e00-\u9fff]/.test(part)
                && !/接口|模块|[a-zA-Z]{2}|[{}\[\]=_]/.test(part));
        const reason = run.state === "FAILED" && parts.find(part => /失败|不足|未能|无法|超时|已满|不匹配/.test(part));
        const brief = reason || parts[0] || "";
        if (!brief && run.state === "FAILED") return "请查看日志";
        return brief.length > 44 ? brief.slice(0, 43) + "…" : brief;
    }

    function duration(first, last) {
        const ms = Date.parse(last) - Date.parse(first);
        return Number.isFinite(ms) && ms >= 0 ? `${+(ms / 1000).toFixed(2)} 秒` : "";
    }

    function describeArea(area) {
        if (!area || !["firstX", "firstY", "firstZ", "secondX", "secondY", "secondZ"]
                .every(key => Number.isFinite(area[key]))) return "";
        return `(${area.firstX}, ${area.firstY}, ${area.firstZ}) 至 (${area.secondX}, ${area.secondY}, ${area.secondZ})`;
    }

    // Only describe a configured binding when its storage area contains the opened chest.
    function chestConfiguration(details, zones) {
        const match = /BlockPosition\[x=(-?\d+), y=(-?\d+), z=(-?\d+)\]/.exec(details);
        if (!match) return "";
        const point = match.slice(1).map(Number);
        const matches = [];
        for (const zone of zones) {
            for (const binding of asObjects(zone.bindings)) {
                const area = binding.storageArea;
                if (area && ["X", "Y", "Z"].every((axis, index) => {
                    const ends = [area[`first${axis}`], area[`second${axis}`]];
                    return point[index] >= Math.min(...ends) && point[index] <= Math.max(...ends);
                })) {
                    matches.push([zone.name, binding.name, binding.ruleId].filter(Boolean).join(" / "));
                }
            }
        }
        return matches.length ? `（对应配置：${matches.join("、")}）` : "";
    }

    const actionLabels = {
        "game.useItemOn": "使用物品", "game.closeContainer": "关闭容器",
        "NavigationPort.startInteraction": "接近目标",
        "navigation.interaction": "前往目标", "navigation.path.start": "开始寻路",
        "storage.confirm": "核对存取数量", "inventory.observe": "核对背包"
    };

    function displayDetails(details) {
        return details.replace(/BlockPosition\[x=(-?\d+), y=(-?\d+), z=(-?\d+)\]/g, "($1, $2, $3)")
            .replace(/AreaBounds\[firstX=(-?\d+), firstY=(-?\d+), firstZ=(-?\d+), secondX=(-?\d+), secondY=(-?\d+), secondZ=(-?\d+)\]/g,
                (_, x, y, z, endX, endY, endZ) => x === endX && y === endY && z === endZ
                    ? `(${x}, ${y}, ${z})` : `(${x}, ${y}, ${z}) 至 (${endX}, ${endY}, ${endZ})`)
            .replace(/^(WAITING|RUNNING|SUCCEEDED|FAILED):/, "")
            .replace(/^openContainer=/, "").replace(/; (collected|managed)=\{\}/g, "")
            .replace(/; managed=\{/g, "；任务背包={").replace(/; collected=\{/g, "；已拾取={");
    }

    function compactTimeline(events, zones) {
        const lines = [];
        const checks = new Map();
        const lastProgress = new Map();
        let scope;
        function write(event, message) {
            const clock = asText(event.time).replace(/^.*T/, "").replace(/(\.\d{3})\d+Z$/, "$1Z");
            const prefix = event.mealName ? `【${event.mealName}】` : "";
            lines.push(`${clock}  ${prefix}${event.phase === "CLEANUP" ? "收尾" : "执行"} ${event.step || "—"}  ${message}`);
        }
        function flushChecks() {
            for (const check of checks.values()) {
                const span = duration(check.first.time, check.last.time);
                write(check.first, `${check.label} · ${displayDetails(check.target)} · ${check.outcome}，记录 ${check.count} 次`
                    + (check.count > 1 && span ? `，历时 ${span}` : "")
                    + (check.position ? `，最后位置 ${check.position}` : ""));
            }
            checks.clear();
        }
        for (const event of events) {
            const { kind, operation } = event;
            const details = asText(event.details);
            const step = [event.runId, event.phase, event.step, event.module].join("/");
            if (step !== scope) {
                flushChecks();
                lastProgress.clear();
                scope = step;
            }
            const reach = operation === "navigation.reach";
            if (kind === "DECISION" && (reach || operation === "navigation.standingRange")) {
                const target = details.match(/(?:target|standingArea)=([^;]+)/)?.[1];
                const outcome = details.match(reach ? /\binRange=(true|false)/ : /\bsettled=(true|false)/)?.[1];
                if (target && outcome) {
                    const label = reach ? "距离检查" : "站位检查";
                    const key = label + target;
                    if (checks.has(key) && checks.get(key).result !== outcome) flushChecks();
                    // A double chest may alternate between its two halves during one approach.
                    if (!checks.has(key) && checks.size) {
                        const previous = checks.values().next().value;
                        if (checks.size >= 2 || previous.label !== label
                                || Date.parse(event.time) !== Date.parse(previous.last.time)) flushChecks();
                    }
                    const check = checks.get(key) || { first: event, count: 0, label, target, result: outcome,
                        outcome: reach ? (outcome === "true" ? "可交互" : "尚未够到")
                            : (outcome === "true" ? "已到位" : "尚未站定") };
                    check.count++;
                    check.last = event;
                    check.position = details.match(/player=(\([^)]*\))/)?.[1];
                    checks.set(key, check);
                    continue;
                }
            }
            if (kind === "CALL" || kind === "RETURN") {
                if (!(operation in actionLabels) && !/fail|error|timeout|失败|异常|超时/i.test(details)) continue;
            }
            const progress = ["STATE", "WAIT", "RESULT", "INVENTORY"].includes(kind);
            const key = kind === "STATE" ? kind : `${kind}/${operation}`;
            const signature = `${operation}/${details}`;
            if (progress && lastProgress.get(key) === signature) continue;
            flushChecks();
            if (progress) lastProgress.set(key, signature);
            else lastProgress.clear();
            const label = actionLabels[operation] || diagnosticLabel(kind) || operation || "记录";
            const action = operation === "game.useItemOn" && details.startsWith("openContainer=")
                ? "打开容器" : label;
            const extra = action === "打开容器" && !event.mealName ? chestConfiguration(details, zones) : "";
            const elapsed = kind === "WAIT" && event.elapsedMillis > 0 ? `（已等待 ${event.elapsedMillis / 1000} 秒）` : "";
            write(event, `${action}  ${displayDetails(details)}${extra}${elapsed}`);
        }
        flushChecks();
        return lines;
    }

    function logExportTarget({runs, scans, triggerStatuses, eatingTaskIds}) {
        const foodIds = new Set(eatingTaskIds);
        for (const trigger of asObjects(triggerStatuses)) {
            if (trigger.type === "FOOD_LEVEL_AT_OR_BELOW" && trigger.targetTaskId) foodIds.add(trigger.targetTaskId);
        }
        const candidates = exportRuns(runs);
        const main = candidates.filter(item => !foodIds.has(item.taskId));
        const active = main.find(item => item.state === "RUNNING")
            || main.find(item => ACTIVE_RUN_STATES.includes(item.state));
        const run = active || main[0];
        const scan = scans?.[0];
        if (!active && scan && (!run || Date.parse(scan.finishedAt) > Date.parse(run.updatedAt || run.startedAt))) {
            return {scan};
        }
        if (!run) return {run: candidates[0], meals: []};
        const start = Date.parse(run.startedAt);
        const end = active ? Infinity : Date.parse(run.updatedAt);
        const meals = candidates.filter(item => foodIds.has(item.taskId)
            && Date.parse(item.startedAt) <= end && Date.parse(item.updatedAt) >= start);
        return {run, meals};
    }

    function exportCurrentRun(batch, runId, run = {}, mealLogs = []) {
        const context = batch.context;
        const snapshot = { ...context?.run, ...run };
        const events = asObjects(batch.events).filter(event => event.runId === runId);
        // Queue time can precede actual execution. Sequence numbers also disambiguate same-tick events.
        const started = batch.truncated ? null
            : events.find(event => event.kind === "STATE" && event.operation === "RUNNING");
        const startTime = Date.parse(context?.capturedAt || started?.time || snapshot.startedAt);
        const active = ACTIVE_RUN_STATES.includes(snapshot.state);
        const endTime = active ? Infinity : Date.parse(snapshot.updatedAt);
        const finalSequence = active ? Infinity : events.at(-1)?.sequence;
        let missingMeals = false;
        for (const {meal, log} of mealLogs) {
            if (!log || log.session !== batch.session || log.truncated || !log.events?.length) missingMeals = true;
            if (!log || log.session !== batch.session) continue;
            for (const event of asObjects(log.events)) {
                if (event.runId !== meal.runId || event.operation === "QUEUED") continue;
                const time = Date.parse(event.time);
                if (!(time >= startTime && time <= endTime)
                        || event.sequence < started?.sequence || event.sequence > finalSequence) continue;
                events.push({...event, mealName: meal.taskName || "自动进食"});
            }
        }
        if (mealLogs.length) events.sort((a, b) => a.sequence - b.sequence || Date.parse(a.time) - Date.parse(b.time));
        const zones = asObjects(context?.categoryZones);
        const status = RUN_STATE_LABELS[snapshot.state] || snapshot.state || "未记录";
        const end = [events.at(-1)?.time, snapshot.updatedAt].filter(Boolean).sort((a, b) =>
            Date.parse(b) - Date.parse(a))[0];
        const elapsed = duration(snapshot.startedAt, end);
        const lines = ["Stowling 任务日志", "", "【任务摘要】",
            `任务：${snapshot.taskName || "未命名任务"}`, `运行编号：${runId}`,
            `Stowling 版本：${context?.versions?.stowling || "未记录"}`, `状态：${status}`];
        if (snapshot.startedAt) lines.push(`开始时间：${snapshot.startedAt}`);
        if (elapsed) lines.push(`已运行：${elapsed}`);
        if (snapshot.message) lines.push(`最近状态：${snapshot.message}`);
        lines.push("", "【相关配置】");
        if (!context) lines.push("该运行未记录启动配置快照（旧版或记录已轮换）。");
        else {
            if (context.task?.name) lines.push(`启动任务：${context.task.name}`);
            for (const zone of zones) lines.push([`分类区：${zone.name || zone.id || "未命名"}`,
                describeArea(zone.overallArea), `${zone.bindings?.length || 0} 条绑定`].filter(Boolean).join(" · "));
            if (context.lockedSlots?.length) lines.push(`锁定背包栏位：${context.lockedSlots.join("、")}`);
            if (lines.at(-1) === "【相关配置】") lines.push("详见完整导出的启动配置。");
        }
        lines.push("", "【运行经过】");
        if (batch.truncated) lines.push("保留日志已轮换，较早记录可能缺失。");
        if (missingMeals) lines.push("部分进食明细未能读取或已轮换。");
        const timeline = compactTimeline(events, zones);
        if (!timeline.length) lines.push("暂无关键事件记录。");
        for (const line of timeline) lines.push(line);
        lines.push("", "【结果】", [status, snapshot.message].filter(Boolean).join(" · "));
        if (snapshot.totalSteps != null) lines.push(`任务进度：${snapshot.completedSteps ?? 0}/${snapshot.totalSteps} 步`);
        if (Object.keys(snapshot.storageToVerify || {}).length) {
            lines.push(`待核对物品：${JSON.stringify(snapshot.storageToVerify)}`);
        }
        if (batch.restockResult?.runId === runId) {
            lines.push("本轮补货明细", JSON.stringify(batch.restockResult, null, 2));
        }
        return lines.join("\n");
    }

    /**
     * @param {Array<object>} runs
     * @returns {Array<object>}
     */
    function exportRuns(runs) {
        return asObjects(runs).filter((run) => run.runId && run.state !== "QUEUED")
            .sort((left, right) => (Date.parse(right.updatedAt || right.startedAt) || 0)
                - (Date.parse(left.updatedAt || left.startedAt) || 0));
    }

    const DIAGNOSTIC_HEADER = "序号\t时间\t运行ID\t阶段\t步骤\t模块\t类型\t接口/操作\t耗时毫秒\t合并次数\t详情";

    function diagnosticRow(event) {
        return [event.sequence, event.time, event.runId, event.phase, event.step, event.module,
            event.kind, event.operation, event.elapsedMillis, event.repeated, event.details].map(value => {
                const field = String(value ?? "");
                return /["\t\r\n]/.test(field) ? '"' + field.replaceAll('"', '""') + '"' : field;
            }).join("\t");
    }

    /**
     * @param {object} batch
     * @param {string} [runId]
     * @param {boolean} [detailed]
     * @returns {string}
     */
    function exportDiagnostics(batch, runId = "", detailed = true) {
        const events = asObjects(batch.events).filter((event) => !runId || event.runId === runId);
        const lines = ["Stowling 运行诊断 · 格式 2",
            `会话=${batch.session}; 首条=${batch.firstAvailable}; 最新=${batch.latestSequence}`,
            `运行=${runId || "全部"}; 模式=${detailed ? "完整接口日志" : "精简日志"}`,
            batch.truncated ? "保留日志已轮换，较早记录可能缺失。" : "",
            DIAGNOSTIC_HEADER];
        const previous = new Map();
        for (const event of events) {
            if (!detailed && ["CALL", "RETURN"].includes(event.kind)) continue;
            const key = [event.phase, event.step, event.module, event.kind, event.operation].join(":");
            if (!detailed && ["WAIT", "STATE", "INVENTORY"].includes(event.kind)
                    && previous.get(key) === event.details) continue;
            previous.set(key, event.details);
            lines.push(diagnosticRow(event));
        }
        return lines.join("\n");
    }

    /**
     * @param {string} kind
     * @returns {string}
     */
    function diagnosticLabel(kind) {
        return DIAGNOSTIC_LABELS[kind] || kind;
    }

    window.StowlingTaskMonitorModel = Object.freeze({
        queueEntries,
        createLogBuffer,
        refreshProgress,
        restockProgress,
        progressMessage,
        diagnosticMessage,
        exportDiagnostics,
        exportCurrentRun,
        exportRuns,
        logExportTarget,
        diagnosticLabel
    });
})();
