package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
        assertFalse(session.begin(FIRST));
        access.menu = new Object();
        session.retain(FIRST);
        assertTrue(session.begin(FIRST));
        session.retain(FIRST);
        assertTrue(session.begin(FIRST));
        assertEquals(0, access.closed);
        session.retain(FIRST);
        session.close();
        session.close();
        assertEquals(1, access.closed);
        assertFalse(session.begin(FIRST));
    }

    @Test
    void changedTargetClosesMenuButAnExternalMenuIsNeverAdoptedOrClosed() {
        var access = new Access();
        var session = new MinecraftStorageSession(access);
        access.menu = new Object();
        session.retain(FIRST);
        assertFalse(session.begin(SECOND));
        assertEquals(1, access.closed);
        access.menu = new Object();
        session.retain(SECOND);
        access.menu = new Object();
        assertFalse(session.begin(SECOND));
        assertEquals(1, access.closed);
        assertFalse(new MinecraftStorageSession(access).begin(SECOND));
    }

    @Test
    void worldOrRangeChangeAndUnsettledCursorCannotReuseTheMenu() {
        var access = new Access();
        var session = new MinecraftStorageSession(access);
        access.menu = new Object();
        session.retain(FIRST);
        access.valid = false;
        assertFalse(session.begin(FIRST));
        session.close();
    }

    private static ContainerTarget target(int x) {
        return new ContainerTarget(new BlockPosition(x, 64, 0), "minecraft:chest");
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
