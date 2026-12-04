(() => {
    "use strict";

    const tabs = Array.from(document.querySelectorAll("[data-template-tab]"));
    const tabKey = "stowling.settings-template.tab";
    const themeKey = "stowling.settings-template.theme";

    const sidebar = document.getElementById("template-sidebar");
    const drawer = document.getElementById("template-drawer");
    const opener = document.getElementById("drawer-open");
    const compactToggle = document.getElementById("sidebar-toggle");
    const mobile = matchMedia("(max-width: 767px)");

    function placeSidebar() {
        if (mobile.matches) {
            drawer.append(sidebar);
        } else {
            if (drawer.open) drawer.close();
            drawer.before(sidebar);
        }
    }

    placeSidebar();
    mobile.addEventListener("change", placeSidebar);
    opener.addEventListener("click", () => {
        drawer.showModal();
        opener.setAttribute("aria-expanded", "true");
        sidebar.querySelector('[aria-selected="true"]').focus();
    });
    document.getElementById("drawer-close").addEventListener("click", () => drawer.close());
    drawer.addEventListener("close", () => opener.setAttribute("aria-expanded", "false"));
    drawer.addEventListener("click", event => {
        if (event.target === drawer && event.clientX >= drawer.getBoundingClientRect().right) drawer.close();
    });
    compactToggle.addEventListener("click", () => {
        const compact = document.body.classList.toggle("compact-sidebar");
        const label = compact ? "展开侧栏" : "收起侧栏";
        compactToggle.title = label;
        compactToggle.setAttribute("aria-label", label);
        compactToggle.setAttribute("aria-expanded", String(!compact));
        compactToggle.querySelector(".nav-label").textContent = label;
    });

    /** @param {string} name @param {boolean} [persist] @returns {void} */
    function selectTab(name, persist = true) {
        const selected = tabs.find(tab => tab.dataset.templateTab === name) || tabs[0];
        for (const tab of tabs) {
            const active = tab === selected;
            tab.setAttribute("aria-selected", String(active));
            tab.tabIndex = active ? 0 : -1;
            const panel = document.getElementById(tab.getAttribute("aria-controls"));
            panel.hidden = !active;
            panel.inert = !active;
        }
        document.body.dataset.activeTemplate = selected.dataset.templateTab;
        const coordinates = selected.dataset.templateTab === "coordinates";
        document.getElementById("template-page-title").textContent = coordinates ? "坐标管理" : "任务管理";
        document.getElementById("template-page-subtitle").textContent =
            coordinates ? "坐标资源与分类区" : "已保存任务与运行队列";
        document.querySelector(".template-scroll").scrollTop = 0;
        document.dispatchEvent(new CustomEvent("stowling:template-tab-change"));
        if (!persist) return;
        try {
            localStorage.setItem(tabKey, selected.dataset.templateTab);
        } catch {
            // Switching panels does not require browser storage.
        }
    }

    /** @param {string} theme @param {boolean} [persist] @returns {void} */
    function setTheme(theme, persist = true) {
        const selected = theme === "gray" ? "gray" : "green";
        document.documentElement.dataset.theme = selected;
        const button = document.getElementById("template-theme-toggle");
        const green = selected === "green";
        button.textContent = green ? "主题：浅绿" : "主题：深灰";
        button.setAttribute("aria-pressed", String(green));
        button.title = green ? "切换为深灰主题" : "切换为浅绿主题";
        if (!persist) return;
        try {
            localStorage.setItem(themeKey, selected);
        } catch {
            // Theme switching does not require browser storage.
        }
    }

    for (const [index, tab] of tabs.entries()) {
        tab.addEventListener("click", () => {
            selectTab(tab.dataset.templateTab);
            if (drawer.open) drawer.close();
        });
        tab.addEventListener("keydown", event => {
            if (!["ArrowLeft", "ArrowRight", "ArrowUp", "ArrowDown", "Home", "End"].includes(event.key)) return;
            event.preventDefault();
            let next = index;
            if (event.key === "ArrowLeft" || event.key === "ArrowUp") next = (index - 1 + tabs.length) % tabs.length;
            if (event.key === "ArrowRight" || event.key === "ArrowDown") next = (index + 1) % tabs.length;
            if (event.key === "Home") next = 0;
            if (event.key === "End") next = tabs.length - 1;
            selectTab(tabs[next].dataset.templateTab);
            tabs[next].focus();
        });
    }
    document.getElementById("template-theme-toggle").addEventListener("click", () => {
        setTheme(document.documentElement.dataset.theme === "green" ? "gray" : "green");
    });

    let initial = window.location.hash.slice(1);
    if (!initial) {
        try {
            initial = localStorage.getItem(tabKey) || "task";
        } catch {
            initial = "task";
        }
    }
    setTheme(document.documentElement.dataset.theme, false);
    selectTab(initial, false);
})();
