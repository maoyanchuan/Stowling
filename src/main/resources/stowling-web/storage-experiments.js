(() => {
    "use strict";

    const definitions = {
        confirmedOverflowHandoff: ["确认仓库余量后转溢出", "仓库还有未确认数量时，停止向总溢出交接。"],
        drainUnstackableOnStop: ["中断时结算不可堆叠余物", "等待当前箱子的存取回执，再开始收尾。"],
        verifyCleanupRetry: ["重试收尾前核对未确认物品", "保留未确认数量，核对箱子与背包并还原后再重试。"],
        checkPartialBoxDimension: ["访问未满盒前核对维度", "配置的点位在其他维度时停止本次访问。"],
        stopFoodAfterBatch: ["中断补给时只结算当前批次", "确认已发出的取食操作后关箱，保留实际取到的食物。"]
    };

    function fields(kind) {
        switch (kind) {
            case "CLASSIFICATION": return ["confirmedOverflowHandoff", "drainUnstackableOnStop",
                "checkPartialBoxDimension", "verifyCleanupRetry"];
            case "COMBINED": return ["confirmedOverflowHandoff", "checkPartialBoxDimension", "verifyCleanupRetry"];
            case "FOOD": return ["stopFoodAfterBatch", "verifyCleanupRetry"];
            case "MATERIAL":
            case "PICKUP": return ["verifyCleanupRetry"];
            default: return [];
        }
    }

    function labels(kind, flags) {
        return fields(kind).filter(key => flags?.[key]).map(key => definitions[key][0] + "（" + key + "）");
    }

    function setBadge(badge, kind, flags) {
        const names = labels(kind, flags);
        badge.textContent = names.length ? "已启用 · " + names.join("、") : "";
        badge.hidden = !names.length;
    }

    function create(host, keys, existingMenu = false) {
        const el = Stowling.element;
        const body = existingMenu ? host : el("div");
        const menu = existingMenu ? null : StowlingSettings.disclosure("实验性设置", "未启用实验性设置", body);
        let kind;
        if (menu) {
            menu.root.classList.add("task-experiments-section");
            document.addEventListener("stowling:task-debug-mode-changed", refresh);
        }
        const inputs = new Map();
        for (const key of keys) {
            const [name, description] = definitions[key];
            const row = el("label", "task-experiment-row");
            const copy = el("span", "settings-copy");
            const title = el("span", "task-debug-title");
            title.append(el("span", "", name), el("span", "task-debug-badge", "实验性设置"));
            copy.append(title, el("span", "settings-description", description));
            const input = document.createElement("input");
            input.type = "checkbox";
            input.className = "settings-switch";
            input.setAttribute("role", "switch");
            input.setAttribute("aria-label", name);
            input.dataset.storageExperiment = key;
            row.append(copy, input);
            body.append(row);
            inputs.set(key, input);
        }
        function read(scope = kind) {
            return Object.fromEntries(fields(scope).map(key => [key, inputs.get(key).checked]));
        }
        function refresh() {
            const eligible = fields(kind);
            for (const [key, input] of inputs) {
                input.parentElement.hidden = input.parentElement.inert = !eligible.includes(key);
            }
            if (menu) {
                if (eligible.length && !menu.root.parentElement) host.append(menu.root);
                if (!eligible.length) menu.root.remove();
                menu.root.hidden = menu.root.inert = !StowlingTaskDebugMode.enabled();
                if (!eligible.length || menu.root.hidden) menu.setExpanded(false);
                const count = labels(kind, read()).length;
                menu.description.textContent = count ? "已开启 " + count + " 项" : "未启用实验性设置";
            }
        }
        function scope(value) {
            kind = value;
            refresh();
        }
        function set(value, flags) {
            menu?.setExpanded(false);
            for (const [key, input] of inputs) input.checked = flags?.[key] === true;
            scope(value);
        }
        refresh();
        return {read, set, scope};
    }

    window.StowlingStorageExperiments = {create, labels, fields, setBadge};
})();
