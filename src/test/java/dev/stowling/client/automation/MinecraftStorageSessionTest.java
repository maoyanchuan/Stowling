package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import org.junit.jupiter.api.Test;

class MinecraftStorageSessionTest {
    private static final ContainerTarget FIRST = target(0);
    private static final ContainerTarget SECOND = target(1);

    @Test
    void readThenTransferAndRepeatedTransfersReuseOnlyTheOwnedMenu() {
        var access = new Access();
        var session = new MinecraftStorageSession(access);
        assertNull(session.begin(FIRST));
        access.menu = new Object();
        session.retain(FIRST, "minecraft:chest");
        assertEquals("minecraft:chest", session.begin(FIRST));
        session.retain(FIRST, "minecraft:chest");
        assertEquals("minecraft:chest", session.begin(FIRST));
        assertEquals(0, access.closed);
        session.retain(FIRST, "minecraft:chest");
        session.close();
        session.close();
        assertEquals(1, access.closed);
        assertNull(session.begin(FIRST));
    }

    @Test
    void changedTargetClosesMenuButAnExternalMenuIsNeverAdoptedOrClosed() {
        var access = new Access();
        var session = new MinecraftStorageSession(access);
        access.menu = new Object();
        session.retain(FIRST, "minecraft:chest");
        assertNull(session.begin(SECOND));
        assertEquals(1, access.closed);
        access.menu = new Object();
        session.retain(SECOND, "minecraft:barrel");
        access.menu = new Object();
        assertNull(session.begin(SECOND));
        assertEquals(1, access.closed);
        assertNull(new MinecraftStorageSession(access).begin(SECOND));
    }

    @Test
    void worldOrRangeChangeAndUnsettledCursorCannotReuseTheMenu() {
        var access = new Access();
        var session = new MinecraftStorageSession(access);
        access.menu = new Object();
        session.retain(FIRST, "minecraft:chest");
        access.valid = false;
        assertNull(session.begin(FIRST));
        session.close();
    }

    private static ContainerTarget target(int x) {
        return new ContainerTarget(new BlockPosition(x, 64, 0), "container");
    }

    private static final class Access implements MinecraftStorageSession.Access {
        private Object menu;
        private boolean valid = true;
        private int closed;

        @Override
        public Object menu() {
            return menu;
        }

        @Override
        public boolean valid(ContainerTarget target, Object candidate) {
            return valid && candidate != null && candidate == menu;
        }

        @Override
        public void close(Object candidate) {
            if (valid && candidate == menu) {
                closed++;
                menu = null;
            }
        }
    }
}
