package dev.stowling.automation;

/** Filter shulker boxes from the material and food pickers. */
public final class ItemIdentity {
    private ItemIdentity() {}

    public static boolean isBox(String id) {
        return id.equals("minecraft:shulker_box") || id.endsWith("_shulker_box");
    }
}
