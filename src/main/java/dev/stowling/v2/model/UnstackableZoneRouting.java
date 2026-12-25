package dev.stowling.v2.model;

/** Independent classification baseline for zone-owned unstackable remainder routing. */
public final class UnstackableZoneRouting {
    public static final String MODULE = "ROUTE_UNSTACKABLE_ZONE_REMAINDERS";
    public static final String KIND = "UNSTACKABLE_ZONE";

    private UnstackableZoneRouting() {
    }

    public static boolean isDedicated(CategoryZoneDefinition zone) {
        return zone.categoryOptions() != null
                && "unstackable".equals(zone.categoryOptions().recognitionMode())
                || zone.bindings().stream()
                        .allMatch(binding -> "UNSTACKABLE_ITEMS".equals(binding.ruleId()));
    }
}
