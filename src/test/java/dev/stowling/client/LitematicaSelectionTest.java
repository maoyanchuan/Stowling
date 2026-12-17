package dev.stowling.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.stowling.v2.model.AreaBounds;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

class LitematicaSelectionTest {
    record Manager(Selection getCurrentSelection) {}
    record Selection(Box getSelectedSubRegionBox) {}
    record Box(Object getPos1, Object getPos2) {}

    @Test
    void preservesCornerOrderAndNegativeCoordinates() throws Exception {
        var box = new Box(new BlockPos(-25, -43, 92), new BlockPos(-37, -43, 82));
        assertEquals(new AreaBounds(-25, -43, 92, -37, -43, 82),
                LitematicaSelection.readManager(new Manager(new Selection(box))));
    }

    @Test
    void refusesMissingOrIncompatibleSelections() {
        assertThrows(NoSuchMethodException.class, () -> LitematicaSelection.readManager(new Object()));
        assertThrows(IllegalStateException.class, () -> LitematicaSelection.readManager(new Manager(null)));
        assertThrows(IllegalStateException.class,
                () -> LitematicaSelection.readManager(new Manager(new Selection(null))));
        assertThrows(IllegalStateException.class,
                () -> LitematicaSelection.readManager(new Manager(new Selection(new Box(BlockPos.ZERO, null)))));
        assertThrows(IllegalStateException.class,
                () -> LitematicaSelection.readManager(new Manager(new Selection(new Box("?", "?")))));
    }
}
