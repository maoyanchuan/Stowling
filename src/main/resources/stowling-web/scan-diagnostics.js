(() => {
    "use strict";

    const PATH = "/v1/category-zones/scan-diagnostics";
    const OPERATIONS = {PREVIEW: "预览扫描", CONFIRM: "确认母版", SAVE: "保存核对"};
    const STATES = {SUCCEEDED: "成功", PARTIAL: "部分跳过", FAILED: "失败"};

    /** @param {object} scan @returns {string} */
    function label(scan) {
        return `${OPERATIONS[scan.operation] || "扫描"} · ${STATES[scan.state] || scan.state}`;
    }

    /** @param {object} point @returns {string} */
    function position(point) {
        return point ? `(${point.x}, ${point.y}, ${point.z})` : "无";
    }

    /** @param {object} area @returns {string} */
    function bounds(area) {
        return area ? `(${area.firstX}, ${area.firstY}, ${area.firstZ}) → `
            + `(${area.secondX}, ${area.secondY}, ${area.secondZ})` : "未采集";
    }

    /** @returns {Promise<object>} */
    async function history() {
        return window.Stowling.request(PATH);
    }

    /** @returns {Promise<object>} */
    async function clear() {
        return window.Stowling.request(PATH, {method: "DELETE"});
    }

    /** @param {string} id @returns {Promise<object>} */
    async function detail(id) {
        return window.Stowling.request(`${PATH}/${encodeURIComponent(id)}`);
    }

    /** @param {object} entry @returns {{text: string, filename: string}} */
    function output(entry) {
        const version = String(entry.versions?.stowling || "unknown")
            .replace(/[^a-zA-Z0-9._-]/g, "_");
        const date = String(entry.summary.finishedAt).replace(/[^a-zA-Z0-9-]/g, "-");
        const summary = entry.summary;
        const scan = entry.result?.scan;
        const slices = scan?.slices || entry.stages?.find(s => s.stage === "SLICE_RESULTS")?.data;
        const lines = [
            `Stowling 扫描报告 · ${version}`,
            `${label(summary)} · ${summary.message}`,
            `完成时间  ${summary.finishedAt}    耗时  ${summary.elapsedMillis} ms`,
            `选区  ${bounds(summary.area)}`
        ];
        if (scan) {
            lines.push(`沿 ${scan.axis} 轴每 ${scan.step} 格一片，共 ${scan.sliceCount} 片；`
                + `母版为第 ${scan.templateIndex + 1} 片，共 ${scan.templates.length} 组。`);
        }
        const skipped = (slices || []).filter(slice => slice.reason);
        if (skipped.length) {
            lines.push("", `异常片（${skipped.length}）`);
            for (const slice of skipped) {
                const coordinate = /BlockPosition\[x=(-?\d+), y=(-?\d+), z=(-?\d+)\]/g;
                const reason = slice.reason.replace(coordinate, "($1, $2, $3)");
                lines.push(`第 ${slice.index + 1} 片  起点 ${position(slice.origin)}  ${reason}`);
            }
        }
        if (scan) {
            lines.push("", "母版展示位");
            scan.templates.forEach((group, index) => {
                const anchors = scan.markerAnchors?.[group.id];
                const base = anchors?.map(position).join("、");
                lines.push(`第 ${index + 1} 组  储存 ${bounds(group.storageArea)}  `
                    + `展示范围 ${bounds(group.markerArea)}` + (base ? `  展示锚点 ${base}` : ""));
            });
        }
        const numbers = new Map(scan?.templates.map((group, index) => [group.id, index + 1]));
        for (const stage of entry.stages || []) {
            if (stage.stage !== "SLICE_MARKERS") continue;
            lines.push("", `第 ${stage.data.slice + 1} 片 · 现场识别`);
            for (const group of stage.data.groups) {
                const items = group.markers.map(m => `${m.itemId} ${position(m.position)}`);
                lines.push(`  第 ${numbers.get(group.templateId) ?? "?"} 组  `
                    + `${items.join("、") || "无展示物"} → 储存 ${bounds(group.storageArea)}`);
            }
        }
        lines.push("", "完整诊断数据（JSON）", JSON.stringify(entry));
        return {text: lines.join("\n"),
            filename: `stowling-scan-log-${summary.id}-${version}-${date}.txt`};
    }

    /** @param {string} id @returns {Promise<void>} */
    async function download(id) {
        const file = output(await detail(id));
        const blob = new Blob([file.text], {type: "text/plain;charset=utf-8"});
        const url = URL.createObjectURL(blob);
        const link = document.createElement("a");
        link.href = url;
        link.download = file.filename;
        document.body.append(link);
        link.click();
        link.remove();
        window.setTimeout(() => URL.revokeObjectURL(url), 1000);
    }

    /** @param {HTMLElement} root @param {Function} reveal @returns {object} */
    function mount(root, reveal) {
        const UI = window.Stowling;
        const toggle = root.querySelector("#scan-log-toggle");
        const panel = root.querySelector("#scan-log-content");
        const list = root.querySelector("#scan-log-history");
        const message = root.querySelector("#scan-log-message");
        let expanded = false;
        let revision = 0;

        /** @returns {Promise<void>} */
        async function refresh() {
            const current = ++revision;
            if (!expanded) return;
            try {
                const {scans} = await history();
                if (revision !== current) return;
                list.replaceChildren();
                message.textContent = scans.length ? "" : "暂无扫描日志";
                for (const scan of scans) {
                    const row = UI.element("div", "scan-log-row");
                    const time = new Date(scan.finishedAt).toLocaleTimeString("zh-CN");
                    const title = `${time} · ${label(scan)} · ${scan.message}`;
                    const button = UI.element("button", "secondary compact", "导出");
                    button.type = "button";
                    button.setAttribute("aria-label", `导出 ${title}`);
                    button.addEventListener("click", async () => {
                        button.disabled = true;
                        message.textContent = "";
                        try { await download(scan.id); }
                        catch (error) {
                            if (current === revision) message.textContent = error.message || "导出失败";
                        } finally { button.disabled = false; }
                    });
                    row.append(UI.element("span", "", title), button);
                    list.append(row);
                }
            } catch (error) {
                if (revision === current) message.textContent = error.message || "读取日志失败";
            }
        }

        toggle.addEventListener("click", () => {
            expanded = !expanded;
            toggle.setAttribute("aria-expanded", String(expanded));
            reveal(panel, expanded, true);
            void refresh();
        });
        reveal(panel, false, false);
        return {refresh};
    }

    window.StowlingScanDiagnostics = Object.freeze({history, clear, download, output, label, mount});
})();
