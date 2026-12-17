package dev.stowling.client.menu;

import java.util.Locale;

enum ConsoleSection {
    OVERVIEW("index"),
    LOCATIONS("locations"),
    TASKS("tasks"),
    BACKPACK("backpack"),
    STORAGE("storage"),
    SETTINGS("settings");

    private final String key;

    ConsoleSection(String key) {
        this.key = key;
    }

    String key() {
        return key;
    }

    String id() {
        return name().toLowerCase(Locale.ROOT);
    }
}
