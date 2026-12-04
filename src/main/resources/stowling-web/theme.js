try {
    if (window.localStorage.getItem("stowling.theme") === "gray") {
        document.documentElement.dataset.theme = "gray";
    }
    if (window.localStorage.getItem("stowling.sidebar") === "compact") {
        document.documentElement.dataset.sidebar = "compact";
    }
} catch {
    // Keep the document's default theme and sidebar state when storage is blocked.
}
