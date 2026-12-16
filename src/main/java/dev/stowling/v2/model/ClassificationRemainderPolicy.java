package dev.stowling.v2.model;

import java.util.List;

/** Task-local destinations for items left after all selected category zones have run. */
public record ClassificationRemainderPolicy(boolean unclassifiableEnabled,
        String unclassifiableDestinationRef, boolean overflowEnabled, String overflowDestinationRef,
        boolean overflowPackingEnabled, List<String> overflowDestinationRefs) {
    public static final String MODULE = "ROUTE_CLASSIFICATION_REMAINDERS";
    public static final String KIND = "remainderKind";
    public static final String UNCLASSIFIABLE = "UNCLASSIFIABLE";
    public static final String OVERFLOW = "OVERFLOW";
    public static final String OVERFLOW_AND_UNCLASSIFIABLE = "OVERFLOW_AND_UNCLASSIFIABLE";
    public static final String TOTAL_OVERFLOW_FOLLOWS = "totalOverflowFollows";
    public static final String OVERFLOW_PACKING_ENABLED = "overflowPackingEnabled";
    public static final ClassificationRemainderPolicy DEFAULT =
            new ClassificationRemainderPolicy(false, null, false, null);

    public ClassificationRemainderPolicy(boolean unclassifiableEnabled,
            String unclassifiableDestinationRef, boolean overflowEnabled,
            String overflowDestinationRef) {
        this(unclassifiableEnabled, unclassifiableDestinationRef, overflowEnabled,
                overflowDestinationRef, false);
    }

    public ClassificationRemainderPolicy(boolean unclassifiableEnabled,
            String unclassifiableDestinationRef, boolean overflowEnabled,
            String overflowDestinationRef, boolean overflowPackingEnabled) {
        this(unclassifiableEnabled, unclassifiableDestinationRef, overflowEnabled,
                overflowDestinationRef, overflowPackingEnabled, null);
    }

    public ClassificationRemainderPolicy(List<String> overflowDestinationRefs,
            String unclassifiableDestinationRef) {
        this(false, unclassifiableDestinationRef, false, null, false, overflowDestinationRefs);
    }

    public ClassificationRemainderPolicy {
        // Missing means legacy routing. An empty list explicitly disables overflow.
        if (overflowDestinationRefs != null) {
            overflowDestinationRefs = overflowDestinationRefs.stream()
                    .map(ref -> destination(ref, true, "溢出")).distinct().toList();
        }
        unclassifiableDestinationRef = destination(unclassifiableDestinationRef,
                overflowDestinationRefs == null && unclassifiableEnabled, "不可分类");
        overflowDestinationRef = destination(overflowDestinationRef,
                overflowDestinationRefs == null && overflowEnabled, "总溢出");
    }

    private static String destination(String value, boolean enabled, String label) {
        if (value == null || value.isBlank()) {
            if (enabled) throw new IllegalArgumentException("请选择" + label + "存放位置");
            return null;
        }
        var ref = ResourceReference.parse(value);
        if (ref.type() != ResourceType.COORDINATE && ref.type() != ResourceType.REGION
                && ref.type() != ResourceType.WAREHOUSE) {
            throw new IllegalArgumentException(label + "存放位置必须引用坐标点、区域或仓库");
        }
        return ref.encode();
    }

    public void requireSeparateSource(String source) {
        if (source.equals(unclassifiableDestinationRef) || source.equals(overflowDestinationRef)
                || (overflowDestinationRefs != null && overflowDestinationRefs.contains(source))) {
            throw new IllegalArgumentException("不可分类和总溢出位置必须与物品来源分开");
        }
    }
}
