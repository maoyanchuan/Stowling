package dev.stowling.automation;

import java.util.Set;

/** Exact inventory keys retain a readable base ID and an optional routing category. */
public final class ItemIdentity {
    public static final String MIXED_BOX_CATEGORY = "stowling:mixed_contents";
    public static final String NAMED_ITEM_CATEGORY = "stowling:named_item";

    private ItemIdentity() {
    }

    public static String base(String key) {
        int suffix = key.indexOf('#');
        return suffix < 0 ? key : key.substring(0, suffix);
    }

    public static String category(String key) {
        int suffix = key.indexOf('@');
        return suffix < 0 ? base(key) : key.substring(suffix + 1);
    }

    public static String classificationCategory(String key, boolean independentClassification) {
        int alternative = independentClassification ? key.indexOf('~') : -1;
        if (alternative < 0) return category(key);
        int end = key.indexOf('@');
        return end == alternative + 1 ? base(key) : key.substring(alternative + 1, end);
    }

    public static boolean isBox(String key) {
        String base = base(key);
        return base.equals("minecraft:shulker_box") || base.endsWith("_shulker_box");
    }

    public static boolean isNamedLooseSelector(String selector) {
        String key = selector.startsWith("=") ? selector.substring(1) : selector;
        return !isBox(key) && NAMED_ITEM_CATEGORY.equals(classificationCategory(key, true));
    }

    public static boolean isMixedBox(String key) {
        return isBox(key) && MIXED_BOX_CATEGORY.equals(category(key));
    }

    public static boolean isEmptyBox(String key) {
        return isEmptyBox(key, false);
    }

    public static boolean isEmptyBox(String key, boolean useNamedEmptyBoxes) {
        // An empty alternative category records a physically empty, individually named box.
        return isBox(key) && (key.indexOf('@') < 0 || useNamedEmptyBoxes && key.contains("~@"));
    }

    public static String boxContentsCategory(Set<String> itemIds) {
        Set<String> categories = itemIds.stream().map(ItemIdentity::base)
                .collect(java.util.stream.Collectors.toSet());
        return categories.size() == 1 ? categories.iterator().next()
                : categories.isEmpty() ? "" : MIXED_BOX_CATEGORY;
    }

    public static boolean matches(String key, Set<String> categories) {
        return matches(key, categories, false);
    }

    public static boolean matches(String key, Set<String> categories, boolean independentClassification) {
        return categories.contains(key)
                || categories.contains(classificationCategory(key, independentClassification))
                || categories.contains(exact(key));
    }

    public static String exact(String key) {
        return "=" + key;
    }

}
