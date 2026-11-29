package dev.stowling.automation;

import dev.stowling.v2.model.ClassificationRemainderPolicy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

/** Separates missing classifications from classifications whose every target is full. */
public final class ClassificationRemainderPlan {
    private ClassificationRemainderPlan() {
    }

    public static Set<String> select(Map<String, List<ContainerTarget>> routes,
            boolean unclassifiable, BiPredicate<ContainerTarget, String> full) {
        return select(routes, unclassifiable ? ClassificationRemainderPolicy.UNCLASSIFIABLE
                : ClassificationRemainderPolicy.OVERFLOW, full);
    }

    public static Set<String> select(Map<String, List<ContainerTarget>> routes,
            String kind, BiPredicate<ContainerTarget, String> full) {
        boolean unclassifiableOnly = ClassificationRemainderPolicy.UNCLASSIFIABLE.equals(kind);
        boolean includeUnclassifiable = ClassificationRemainderPolicy.OVERFLOW_AND_UNCLASSIFIABLE
                .equals(kind);
        Set<String> result = new LinkedHashSet<>();
        routes.forEach((key, targets) -> {
            boolean matches;
            if (unclassifiableOnly) {
                matches = targets.isEmpty();
            } else if (includeUnclassifiable) {
                matches = targets.isEmpty()
                        || targets.stream().allMatch(target -> full.test(target, key));
            } else {
                matches = !targets.isEmpty()
                        && targets.stream().allMatch(target -> full.test(target, key));
            }
            if (matches) {
                result.add(key);
            }
        });
        return Set.copyOf(result);
    }
}
