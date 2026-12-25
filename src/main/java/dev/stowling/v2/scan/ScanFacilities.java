package dev.stowling.v2.scan;

import java.util.List;

/** Declarations are learned during preview; subsequent reads only compare against them. */
final class ScanFacilities {
    private ScanFacilities() {}

    static boolean matches(CategoryScanDefinition.Facility facility, CategoryScanBlock block,
            String axis, int delta) {
        return block.partner() == null && facility.blockIds().contains(block.blockId())
                && SavedCategoryLayout.shift(facility.position(), axis, delta).equals(block.position());
    }

    static boolean display(CategoryScanDefinition scan, CategoryScanBlock block, int delta) {
        if (block.partner() != null) return false;
        var local = SavedCategoryLayout.shift(block.position(), scan.axis(), -delta);
        return scan.templates().stream().anyMatch(group -> scan.markerAnchors()
                .getOrDefault(group.id(), List.of()).contains(local));
    }
}
