package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.google.gson.Gson;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ClassificationRemainderPolicyTest {
    @Test
    void disabledDestinationsSurviveSerialization() {
        var policy = new ClassificationRemainderPolicy(false, reference("coordinate"),
                false, reference("region"));
        var gson = new Gson();
        assertEquals(policy,
                gson.fromJson(gson.toJson(policy), ClassificationRemainderPolicy.class));
    }

    @Test
    void enabledRoutesRequireAnIndependentSpatialDestination() {
        assertThrows(IllegalArgumentException.class,
                () -> new ClassificationRemainderPolicy(true, null, false, null));
        assertThrows(IllegalArgumentException.class,
                () -> new ClassificationRemainderPolicy(true, reference("task"), false, null));
        String source = reference("region");
        var policy = new ClassificationRemainderPolicy(true, source, false, null);
        assertThrows(IllegalArgumentException.class, () -> policy.requireSeparateSource(source));
    }

    @Test
    void independentRoundRetainsOverflowPolicyWithoutLegacyRoutingSteps() {
        var policy = new ClassificationRemainderPolicy(true, reference("coordinate"),
                true, reference("region"));
        String source = reference("region");
        var definition = new AutoClassifyDefinition(UUID.randomUUID(), "分类", false, false, true,
                null, null, source, List.of(new AutoClassifyAreaDefinition(reference("category-zone")),
                        new AutoClassifyAreaDefinition(reference("category-zone"))),
                TaskPriority.NORMAL, true, null, null, reference("warehouse"), null,
                AutoClassifyDefinition.Kind.CLASSIFICATION, null, null, null, false, policy);
        var steps = AutoClassifyTaskFactory.tasks(definition, List.of()).getFirst().steps();
        assertEquals(List.of(AutoClassifyDefinition.CLASSIFICATION_MODULE), steps.stream().map(TaskStep::moduleId).toList());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(),
                AutoClassifyTaskFactory.tasks(definition, List.of()), List.of(), List.of(),
                List.of(), List.of(), List.of(definition));
        var normalized = TaskFlowNormalizer.normalize(config);
        var settings = normalized.autoClassifyTasks().getFirst();
        assertEquals(definition.overflowDestinationRef(), settings.overflowDestinationRef());
        assertEquals(policy.overflowDestinationRef(), settings.remainderPolicy().overflowDestinationRef());
        assertEquals(List.of(AutoClassifyDefinition.CLASSIFICATION_MODULE),
                normalized.tasks().getFirst().steps().stream().map(TaskStep::moduleId).toList());
    }

    @Test
    void splitDestinationsAreIndependentOrderedAndSeparateFromSource() {
        String a = reference("region"), b = reference("coordinate"), c = reference("warehouse");
        var policy = new ClassificationRemainderPolicy(List.of(a, b, " " + a, c, b), b);
        assertEquals(List.of(a, b, c), policy.overflowDestinationRefs());
        assertEquals(b, policy.unclassifiableDestinationRef());
        for (String ref : List.of(a, b, c)) {
            assertThrows(IllegalArgumentException.class, () -> policy.requireSeparateSource(ref));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new ClassificationRemainderPolicy(List.of(), c).requireSeparateSource(c));
        assertNull(new ClassificationRemainderPolicy(List.of(), " ").unclassifiableDestinationRef());
    }

    @Test
    void splitRoutingKeepsOnlyReferencesThroughActionSerialization() {
        var region = new RegionDefinition(UUID.randomUUID(), "纯盒", 1, 64, 0, 1, 64, 0,
                true, RegionStorageMode.BOX_PURE);
        var refs = List.of("region:" + region.id(), reference("warehouse"), reference("coordinate"));
        for (var unmatched : refs) {
            var definition = new AutoClassifyDefinition(UUID.randomUUID(), "分类", false, false, true,
                    null, null, reference("region"), List.of(new AutoClassifyAreaDefinition(reference("category-zone"))),
                    TaskPriority.NORMAL, false, null, null, null, null, AutoClassifyDefinition.Kind.CLASSIFICATION,
                    null, null, null, false, new ClassificationRemainderPolicy(refs, unmatched));
            var routing = ClassificationRouting.resolve(definition, Map.of(region.id(), region));
            var saved = ClassificationRouting.fromParameters(routing.parameters());
            assertEquals(routing, saved);
            assertEquals(refs, saved.overflowTargets().stream().map(t -> t.ref().encode()).toList());
            saved.overflowTargets().forEach(target -> assertNull(target.mode()));
            assertEquals(unmatched, saved.unclassifiableTarget().ref().encode());
            assertNull(saved.unclassifiableTarget().mode());
        }
    }

    @Test
    void pickupAndCombinedRetainLegacySettingsAndPackingPosition() {
        String point = reference("coordinate");
        var cleanup = new TaskCleanupPolicy(null, null, List.of(), point);
        var legacy = new ClassificationRemainderPolicy(true, point, true, reference("region"), true);
        for (var kind : List.of(AutoClassifyDefinition.Kind.COMBINED, AutoClassifyDefinition.Kind.PICKUP)) {
            var definition = new AutoClassifyDefinition(UUID.randomUUID(), "原任务", false, true, true,
                    point, 8, reference("region"), List.of(new AutoClassifyAreaDefinition(reference("category-zone"))),
                    TaskPriority.NORMAL, true, cleanup, null, reference("region"), null, kind,
                    null, null, null, false, legacy);
            assertEquals(point, definition.cleanupPolicy().packingPositionRef());
            assertEquals(legacy, definition.resolvedRemainderPolicy());
            assertEquals(kind == AutoClassifyDefinition.Kind.COMBINED, definition.overflowEnabled());
        }
    }

    private static String reference(String type) {
        return type + ":" + UUID.randomUUID();
    }
}
