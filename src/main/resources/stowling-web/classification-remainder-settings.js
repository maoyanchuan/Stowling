(() => {
    "use strict";

    /** @param {HTMLElement} host @param {HTMLElement} robot @returns {object} */
    function create(host, robot) {
        const S = window.Stowling;
        const Settings = window.StowlingSettings;

        /** @param {string} key @param {string} title @param {string} note @returns {object} */
        function destinationSetting(key, title, note) {
            const enabled = document.createElement("input");
            enabled.id = `auto-${key}-enabled`;
            const location = document.createElement("select");
            location.id = `auto-${key}-location`;
            const row = S.element("label", "move-field");
            row.htmlFor = location.id;
            row.append(S.element("span", "", "存放位置"), location);
            const body = S.element("div");
            body.append(row);
            const section = Settings.optionalSection(title, note, enabled, body);
            section.root.id = `auto-${key}-settings`;
            section.root.querySelector("button").id = `auto-${key}-toggle`;
            return {enabled, location, ...section};
        }

        const unclassifiable = destinationSetting("unclassifiable", "不可分类",
            "未匹配任何目标分类区的物品，送往所选位置。");
        const overflow = destinationSetting("overflow-storage", "总溢出", "");
        const packingRow = host.querySelector("#auto-overflow-packing-row");
        const packingTitle = packingRow?.querySelector(".settings-copy > span:first-child");
        const packingHelp = packingRow?.querySelector("#auto-overflow-packing-help");
        const packingHelpDefault = packingHelp?.textContent || "";
        const robotDescription = robot?.querySelector(".auto-phase-copy small");
        const robotDescriptionDefault = robotDescription?.textContent || "";
        const overflowTitle = overflow.root.querySelector(".settings-option-header strong");
        const overflowDescription = overflow.root.querySelector(
            ".settings-option-header .settings-description");
        overflow.root.querySelector(".settings-detail").append(packingRow);
        const body = S.element("div");
        body.append(unclassifiable.root, overflow.root, robot);
        for (const arrow of body.querySelectorAll(".settings-chevron, .move-task-chevron")) {
            arrow.classList.add("classification-overflow-chevron");
            const icon = document.createElementNS("http://www.w3.org/2000/svg", "svg");
            for (const [name, value] of Object.entries({width: "18", height: "18",
                viewBox: "0 0 24 24", fill: "none", stroke: "currentColor",
                "stroke-width": "1.8", "stroke-linecap": "round", "stroke-linejoin": "round"})) {
                icon.setAttribute(name, value);
            }
            const path = document.createElementNS("http://www.w3.org/2000/svg", "path");
            path.setAttribute("d", "m9 6 6 6-6 6");
            icon.append(path);
            arrow.replaceChildren(icon);
        }
        const section = Settings.disclosure("溢出处理", "", body);
        section.root.id = "auto-overflow-settings";
        section.summary.id = "auto-overflow-toggle";
        const unifiedContainer = S.element("div", "auto-unified-overflow-settings");
        unifiedContainer.id = "auto-unified-overflow-settings";
        unifiedContainer.hidden = true;
        unifiedContainer.inert = true;
        host.append(section.root, unifiedContainer);
        let context = {robotEnabled: false, packingEnabled: false, unified: false};
        let unifiedMode = false;

        /** @param {object} [options] @returns {void} */
        function refresh(options = {}) {
            context = {...context, ...options};
            const unified = context.unified === true;
            if (unified !== unifiedMode) {
                unifiedMode = unified;
                if (unifiedMode) {
                    unifiedContainer.append(robot, overflow.root);
                    unifiedContainer.hidden = false;
                    unifiedContainer.inert = false;
                    section.root.hidden = true;
                    section.root.inert = true;
                } else {
                    const container = section.root.querySelector(
                        ".settings-detail > .task-settings-inner") || body;
                    container.append(unclassifiable.root, overflow.root, robot);
                    unifiedContainer.hidden = true;
                    unifiedContainer.inert = true;
                    section.root.hidden = false;
                    section.root.inert = false;
                }
            }
            unclassifiable.refresh();
            overflow.refresh();
            const total = overflow.enabled.checked;
            const robotEnabled = context.robotEnabled;
            if (unifiedMode) {
                if (overflowTitle) overflowTitle.textContent = "溢出&不可分类";
                overflow.enabled.setAttribute("aria-label", "溢出&不可分类");
                if (packingTitle) packingTitle.textContent = "先打包";
                if (packingHelp) {
                    packingHelp.textContent = "默认关闭；送入此位置的溢出与不可分类物品"
                        + "先续装已有未满盒，再使用空盒，允许杂盒。";
                }
                if (robotDescription) {
                    robotDescription.textContent = total
                        ? "优先接收已匹配分类且全满的溢出物品，装盒入库并记录位置；"
                            + "仓库已满时转交溢出&不可分类。"
                        : "仅接收已匹配分类且全满的溢出物品，装盒入库并记录位置；"
                            + "不可分类物品不入库。";
                }
                if (overflowDescription) {
                    const lead = robotEnabled
                        ? "接收不可分类物品及机器人仓库未接收的溢出余量；"
                        : "接收不可分类物品及已确认满箱的溢出物品；";
                    overflowDescription.textContent = total && context.packingEnabled
                        ? lead + "先续装已有未满盒，再使用空盒，允许杂盒。"
                        : lead + "未接收余量保留在来源。";
                }
                return;
            }
            if (overflowTitle) overflowTitle.textContent = "总溢出";
            overflow.enabled.setAttribute("aria-label", "总溢出");
            if (packingTitle) packingTitle.textContent = "总溢出先打包";
            if (packingHelp) packingHelp.textContent = packingHelpDefault;
            if (robotDescription) robotDescription.textContent = robotDescriptionDefault;
            section.description.textContent = total && robotEnabled
                ? "执行顺序：机器人仓库 → 总溢出"
                : total ? "仅总溢出；未接收余量保留在来源。"
                    : robotEnabled ? "仅机器人仓库；按纯盒／杂盒方式入库。"
                        : "未启用；溢出物品保留在来源。";
            if (unclassifiable.enabled.checked) {
                const following = [robotEnabled ? "机器人仓库" : "", total ? "总溢出" : ""]
                    .filter(Boolean);
                section.description.textContent = following.length
                    ? "执行顺序：不可分类 → " + following.join(" → ")
                    : "仅不可分类；其他余物保留在来源。";
            }
            if (overflowDescription) {
                overflowDescription.textContent = robotEnabled
                    ? "接收机器人仓库未能存入的余量；放不下的物品保留在来源。"
                    : "所有对应分类目标均已满时直接转存；未接收余量保留在来源。";
                if (total && context.packingEnabled) {
                    overflowDescription.textContent =
                        "送入此位置的任务物品先续装已有未满盒，再使用空盒；"
                        + "不可分类共用此位置时同样打包。";
                }
            }
        }

        /** @param {object} values @returns {void} */
        function set(values = {}) {
            const settings = [["unclassifiable", unclassifiable], ["overflow", overflow]];
            for (const [key, setting] of settings) {
                setting.enabled.checked = values?.[`${key}Enabled`] === true;
                const ref = values?.[`${key}DestinationRef`] || "";
                if (ref && !Array.from(setting.location.options).some(item => item.value === ref)) {
                    const missing = new Option("原存放位置已删除，请重新选择", ref);
                    missing.disabled = true;
                    setting.location.append(missing);
                }
                setting.location.value = ref;
            }
            refresh();
        }

        /** @param {Array<object>} locations @returns {void} */
        function resources(locations) {
            for (const setting of [unclassifiable, overflow]) {
                const previous = setting.location.value;
                setting.location.replaceChildren(new Option("请选择存放位置", ""));
                for (const location of locations) {
                    setting.location.append(new Option(location.name, location.id));
                }
                setting.location.value = previous;
                window.StowlingResourcePicker?.group(setting.location, undefined,
                    "coordinate-points", false);
            }
        }

        /** @returns {object} */
        function read() {
            return {
                unclassifiableEnabled: unclassifiable.enabled.checked,
                unclassifiableDestinationRef: unclassifiable.location.value || null,
                overflowEnabled: overflow.enabled.checked,
                overflowDestinationRef: overflow.location.value || null
            };
        }

        refresh();
        return {resources, set, read, refresh};
    }

    window.StowlingClassificationRemainders = Object.freeze({create});
})();
