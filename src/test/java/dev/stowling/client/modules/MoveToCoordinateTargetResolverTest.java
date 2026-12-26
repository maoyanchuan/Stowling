package dev.stowling.client.modules;

import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskStep;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MoveToCoordinateTargetResolverTest {
    private static final Identifier OVERWORLD = Identifier.parse("minecraft:overworld");

    @Test
    void savedCoordinateUsesStandingPositionForOrdinaryMovement() {
        UUID id = UUID.randomUUID();
        var point = new CoordinatePoint(id, "仓库入口", 10, 64, -5, OVERWORLD.toString(), null);

        var result = resolve(List.of(point), Map.of(ConfigValidator.TARGET_REF,
                "coordinate:" + id));

        assertEquals(new BlockPos(10, 64, -5), result.target());
        assertFalse(result.moveToContainer());
        assertEquals("仓库入口", result.targetLabel());
    }

    @Test
    void savedCoordinateKeepsBlockForInteractionMovement() {
        UUID id = UUID.randomUUID();
        var point = new CoordinatePoint(id, "箱子", 10, 64, -5, OVERWORLD.toString(), null);

        var result = resolve(List.of(point), Map.of(
                ConfigValidator.TARGET_REF, "coordinate:" + id,
                ConfigValidator.INTERACT_WITH_TARGET, "true"));

        assertEquals(new BlockPos(10, 64, -5), result.target());
        assertTrue(result.moveToContainer());
    }

    @Test
    void acceptsLegacyCoordinateIdWithAndWithoutPrefix() {
        UUID id = UUID.randomUUID();
        var point = new CoordinatePoint(id, "旧点位", 1, 70, 2, null, null);

        assertEquals(new BlockPos(1, 70, 2),
                resolve(List.of(point), Map.of(ConfigValidator.COORDINATE_ID, id.toString()))
                        .target());
        assertEquals(new BlockPos(1, 70, 2),
                resolve(List.of(point), Map.of(ConfigValidator.COORDINATE_ID, "coordinate:" + id))
                        .target());
    }

    @Test
    void manualCoordinatesTrimWhitespaceAndKeepOriginalLabel() {
        var result = resolve(List.of(), Map.of(
                ConfigValidator.X, " 10 ", ConfigValidator.Y, " -64 ", ConfigValidator.Z, " 5 "));

        assertEquals(new BlockPos(10, -64, 5), result.target());
        assertFalse(result.moveToContainer());
        assertEquals("(10, -64, 5)", result.targetLabel());
    }

    @Test
    void rejectsInvalidMoveInputs() {
        UUID id = UUID.randomUUID();
        var point = new CoordinatePoint(id, "点位", 1, 2, 3, "minecraft:the_nether", null);
        var task = task(Map.of(ConfigValidator.TARGET_REF, "coordinate:" + id));

        assertThrows(IllegalStateException.class,
                () -> MoveToCoordinateTargetResolver.resolve(AppConfig.empty(), task, null));
        assertThrows(IllegalArgumentException.class,
                () -> resolve(List.of(), Map.of(ConfigValidator.TARGET_REF, "coordinate:" + id)));
        assertThrows(IllegalArgumentException.class,
                () -> resolve(List.of(point), Map.of(ConfigValidator.TARGET_REF, "coordinate:" + id)));
        assertThrows(IllegalArgumentException.class,
                () -> resolve(List.of(), Map.of(ConfigValidator.X, "bad", ConfigValidator.Y, "2",
                        ConfigValidator.Z, "3")));
        assertThrows(IllegalArgumentException.class,
                () -> MoveToCoordinateTargetResolver.resolve(AppConfig.empty(),
                        new TaskDefinition(UUID.randomUUID(), "其他", List.of(
                                TaskStep.action(UUID.randomUUID(), "OTHER", Map.of()))), OVERWORLD));
    }

    private static MoveToCoordinateParameters resolve(List<CoordinatePoint> coordinates,
            Map<String, String> parameters) {
        return MoveToCoordinateTargetResolver.resolve(config(coordinates), task(parameters), OVERWORLD);
    }

    private static AppConfig config(List<CoordinatePoint> coordinates) {
        return new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, coordinates, List.of(), List.of(),
                List.of());
    }

    private static TaskDefinition task(Map<String, String> parameters) {
        return new TaskDefinition(UUID.randomUUID(), "移动", List.of(
                TaskStep.action(UUID.randomUUID(), ConfigValidator.MOVE_TO_COORDINATE, parameters)));
    }
}
