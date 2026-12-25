package dev.stowling.v2.category;

import java.util.List;

/** Saved rule identifiers and labels used by the editors and configuration validator. */
public final class CategoryRuleRegistry {
    public static final String CONTAINER_CONTENTS = "MARKER_CONTAINER_CONTENTS";
    public static final String UNSTACKABLE = "UNSTACKABLE_ITEMS";

    private static final CategoryRuleRegistry STANDARD = new CategoryRuleRegistry();
    private final List<CategoryRuleDefinition> definitions = List.of(
            new CategoryRuleDefinition("DIRECT_BLOCK_ID", "智能识别",
                    "自动读取摆放方块、展示框、展示架和花盆内物品，并将物品 ID 与待存物品精确比较。"),
            new CategoryRuleDefinition(CONTAINER_CONTENTS, "标记箱/木桶",
                    "读取标记箱或木桶的全部物品，默认对应同列储存区；可选择对应整片储存区。"),
            new CategoryRuleDefinition(UNSTACKABLE, "不可堆叠物品（排除潜影盒）",
                    "读取展示框样品，按原版红石分类分组收纳不可堆叠物品，排除潜影盒。"));

    private CategoryRuleRegistry() {}

    public static CategoryRuleRegistry standard() {
        return STANDARD;
    }

    public CategoryRuleDefinition require(String id) {
        return definitions.stream().filter(rule -> rule.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("unknown category rule: " + id));
    }

    public List<CategoryRuleDefinition> definitions() {
        return definitions;
    }
}
