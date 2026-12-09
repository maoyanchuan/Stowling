try {
    if (window.localStorage.getItem("stowling.theme") === "gray") {
        document.documentElement.dataset.theme = "gray";
    }
    if (window.localStorage.getItem("stowling.sidebar") === "compact") {
        document.documentElement.dataset.sidebar = "compact";
    }
    const shell = JSON.parse(window.sessionStorage.getItem("stowling.shell-state") || "null");
    if (shell?.connected === true) {
        document.documentElement.dataset.shellConnected = "true";
    }
    if (window.sessionStorage.getItem("stowling.page-fade") === "1") {
        window.sessionStorage.removeItem("stowling.page-fade");
        document.documentElement.dataset.pageEntering = "true";
    }
} catch {
    // Keep the document's default theme and sidebar state when storage is blocked.
}
