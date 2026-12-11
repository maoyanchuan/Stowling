package dev.stowling.navigation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;

class ShulkerWalkSurfaceTest {
    @Test
    void closedSupportedLidNeedsBothTakeoffAndLandingClearance() {
        var player = new AABB(0.2,0,0.2,0.8,1.8,0.8);
        var landing = player.move(1,1,0);
        assertTrue(ShulkerWalkSurface.canStand(true,true,landing,player, body -> true));
        assertFalse(ShulkerWalkSurface.canStand(false,true,landing,player, body -> true));
        assertFalse(ShulkerWalkSurface.canStand(true,false,landing,player, body -> true));
        for (var obstruction : List.of(new AABB(0,2,0,1,3,1), new AABB(1,2,0,2,3,1),
                new AABB(1,3,0,2,4,1))) {
            assertFalse(ShulkerWalkSurface.canStand(true,true,landing,player, body -> !body.intersects(obstruction)));
        }
    }

    @Test
    void removingABoxFromTheRouteRevokesItsSupport() {
        ShulkerWalkSurface.publish(Set.of(new BlockPos(1,0,0)));
        try {
            assertTrue(ShulkerWalkSurface.supports(1,0,0));
            assertFalse(ShulkerWalkSurface.supports(0,0,1));
        } finally {
            ShulkerWalkSurface.publish(Set.of());
        }
        assertFalse(ShulkerWalkSurface.supports(1,0,0));
    }

    @Test
    void bothWalkOnHooksMatchTheInstalledPathfinder() throws Exception {
        var helper = new ClassNode();
        try (var in = getClass().getResourceAsStream("/baritone/cc.class")) {
            new ClassReader(in).accept(helper,ClassReader.SKIP_CODE);
        }
        var hook = new ClassNode();
        try (var in = getClass().getResourceAsStream("/dev/stowling/client/mixin/BaritoneWalkSurfaceMixin.class")) {
            new ClassReader(in).accept(hook,ClassReader.SKIP_CODE);
        }
        int matched = 0;
        for (var method : hook.methods) {
            if (method.visibleAnnotations == null) continue;
            for (var annotation : method.visibleAnnotations) {
                if (!annotation.desc.equals(Type.getDescriptor(org.spongepowered.asm.mixin.injection.Inject.class))) continue;
                int index = annotation.values.indexOf("method");
                var selectors = (List<?>)annotation.values.get(index + 1);
                for (var selector : selectors) {
                    assertTrue(helper.methods.stream().anyMatch(m -> (m.name + m.desc).equals(selector)));
                    matched++;
                }
            }
        }
        assertEquals(2,matched);
    }
}
