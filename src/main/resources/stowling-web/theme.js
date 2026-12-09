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
} catch {
    // Keep the document's default theme and sidebar state when storage is blocked.
}
