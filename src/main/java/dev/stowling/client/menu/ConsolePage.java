package dev.stowling.client.menu;

import java.net.URI;
import java.util.Locale;

enum ConsolePage {
    OVERVIEW("index"),
    TASKS("tasks"),
    COORDINATES("coordinates"),
    ZONES("category-zones"),
    BACKPACK("backpack"),
    STORAGE("storage"),
    ACCOUNTS("accounts");

    private final String page;

    ConsolePage(String page) {
        this.page = page;
    }

    String translationKey() {
        return "menu.stowling." + page;
    }

    boolean matches(String label, String query) {
        return label.toLowerCase(Locale.ROOT).contains(query.strip().toLowerCase(Locale.ROOT));
    }

    URI address(int port) {
        return URI.create("http://127.0.0.1:" + port + "/" + page + ".html");
    }
}
