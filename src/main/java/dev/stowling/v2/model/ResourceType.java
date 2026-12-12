package dev.stowling.v2.model;

public enum ResourceType {
    COORDINATE("coordinate"),
    REGION("region"),
    WAREHOUSE("warehouse"),
    CATEGORY_ZONE("category-zone"),
    FOLDER("folder"),
    TASK("task"),
    OUTPUT("output");

    private final String prefix;

    ResourceType(String prefix) {
        this.prefix = prefix;
    }

    public String prefix() {
        return prefix;
    }
}
