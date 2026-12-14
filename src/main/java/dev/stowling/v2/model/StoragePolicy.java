package dev.stowling.v2.model;

public record StoragePolicy(
        StorageMode mode,
        int loosePercent,
        boolean allowPartialBoxes,
        AreaBounds packingArea,
        boolean refillLoose,
        Integer looseSlots,
        String partialBoxDestinationRef,
        boolean refillLooseFullBoxes,
        String arrangement
) {
    public StoragePolicy(StorageMode mode, int loosePercent, boolean allowPartialBoxes,
            AreaBounds packingArea, boolean refillLoose, Integer looseSlots,
            String partialBoxDestinationRef, boolean refillLooseFullBoxes) {
        this(mode, loosePercent, allowPartialBoxes, packingArea, refillLoose, looseSlots,
                partialBoxDestinationRef, refillLooseFullBoxes, null);
    }

    public static String arrangementOrDefault(String value) {
        return switch (value == null ? "none" : value) {
            case "none", "fixed-loose", "fixed-box", "compact-loose", "compact-box" ->
                    value == null ? "none" : value;
            default -> throw new IllegalArgumentException("箱内排列方式无效");
        };
    }

    public boolean ordered() { return mode == StorageMode.MIXED && !arrangement.equals("none"); }
    public boolean boxesFirst() { return arrangement.endsWith("-box"); }
    public boolean compact() { return arrangement.startsWith("compact-"); }

    public StoragePolicy(StorageMode mode, int loosePercent, boolean allowPartialBoxes,
            AreaBounds packingArea, boolean refillLoose, Integer looseSlots,
            String partialBoxDestinationRef) {
        this(mode, loosePercent, allowPartialBoxes, packingArea, refillLoose, looseSlots,
                partialBoxDestinationRef, false);
    }

    public StoragePolicy(StorageMode mode, int loosePercent, boolean allowPartialBoxes,
            AreaBounds packingArea, boolean refillLoose) {
        this(mode, loosePercent, allowPartialBoxes, packingArea, refillLoose, null, null, false);
    }

    public static final StoragePolicy DEFAULT =
            new StoragePolicy(StorageMode.NORMAL, 50, false, null);

    public StoragePolicy {
        arrangement = arrangementOrDefault(arrangement);
        mode = mode == null ? StorageMode.NORMAL : mode;
        allowPartialBoxes = mode == StorageMode.BOX_ONLY || allowPartialBoxes;
        refillLooseFullBoxes = mode == StorageMode.MIXED && refillLoose && refillLooseFullBoxes;
        if (loosePercent < 0 || loosePercent > 100) {
            throw new IllegalArgumentException("散装比例必须在 0 到 100 之间");
        }
        if (looseSlots != null && (looseSlots < 0 || looseSlots > 54)) {
            throw new IllegalArgumentException("散装槽位必须为 0 到 54 格");
        }
        if (mode == StorageMode.PER_ITEM_MIXED && (looseSlots == null || looseSlots == 0)) {
            throw new IllegalArgumentException("按同种物品组数打包需要指定保留组数");
        }
        if (partialBoxDestinationRef == null || partialBoxDestinationRef.isBlank()) {
            partialBoxDestinationRef = null;
        } else {
            ResourceReference ref = ResourceReference.parse(partialBoxDestinationRef);
            if (ref.type() != ResourceType.COORDINATE && ref.type() != ResourceType.REGION) {
                throw new IllegalArgumentException("未满盒位置必须引用坐标或区域");
            }
            partialBoxDestinationRef = ref.encode();
        }
    }

    public StoragePolicy(StorageMode mode, int loosePercent, boolean allowPartialBoxes,
            AreaBounds packingArea) {
        this(mode, loosePercent, allowPartialBoxes, packingArea, false);
    }

    public StoragePolicy shift(int x, int z) {
        return new StoragePolicy(mode, loosePercent, allowPartialBoxes,
                packingArea == null ? null : packingArea.shift(x, 0, z), refillLoose,
                looseSlots, partialBoxDestinationRef, refillLooseFullBoxes, arrangement);
    }
}
