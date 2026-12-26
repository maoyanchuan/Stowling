package dev.stowling.client;

import dev.stowling.Stowling;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import net.fabricmc.loader.api.FabricLoader;

final class BaritoneShutdown {
    private static final String BARITONE_MOD_ID = "baritone";
    private static final String BARITONE_API_CLASS = "baritone.api.BaritoneAPI";
    private static final String BARITONE_PACKAGE_PREFIX = "baritone.";
    private static final int MAX_TRAVERSAL_DEPTH = 6;
    private static final long TERMINATION_WAIT_MILLIS = 500L;

    private BaritoneShutdown() {
    }

    static void shutdownIfLoaded() {
        if (!FabricLoader.getInstance().isModLoaded(BARITONE_MOD_ID)) {
            return;
        }
        try {
            Class<?> apiClass = Class.forName(BARITONE_API_CLASS);
            Object provider = apiClass.getMethod("getProvider").invoke(null);
            if (provider == null) {
                return;
            }
            Object rawInstances = provider.getClass().getMethod("getAllBaritones").invoke(provider);
            if (rawInstances instanceof Collection<?> instances) {
                shutdownInstances(instances, BARITONE_PACKAGE_PREFIX);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            Stowling.LOGGER.warn(
                    "Stowling Baritone shutdown cleanup failed ({})",
                    exception.getClass().getSimpleName()
            );
        }
    }

    static int shutdownInstances(Collection<?> instances, String allowedPackagePrefix) {
        if (instances == null || instances.isEmpty()) {
            return 0;
        }
        Set<Object> visitedObjects = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<Class<?>> visitedClasses = Collections.newSetFromMap(new IdentityHashMap<>());
        Set<ExecutorService> executors = new LinkedHashSet<>();

        for (Object instance : instances) {
            if (instance == null) {
                continue;
            }
            cancelActivePathing(instance);
            collectExecutors(
                    instance, allowedPackagePrefix, 0,
                    visitedObjects, visitedClasses, executors
            );
        }

        int stopped = 0;
        for (ExecutorService executor : executors) {
            if (stopExecutor(executor)) {
                stopped++;
            }
        }
        return stopped;
    }

    private static void cancelActivePathing(Object baritone) {
        try {
            Object pathing = baritone.getClass().getMethod("getPathingBehavior").invoke(baritone);
            if (pathing != null) {
                pathing.getClass().getMethod("cancelEverything").invoke(pathing);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            // Best-effort cancellation before shutting down background pools.
        }
    }

    private static void collectExecutors(
            Object value,
            String allowedPackagePrefix,
            int depth,
            Set<Object> visitedObjects,
            Set<Class<?>> visitedClasses,
            Set<ExecutorService> executors
    ) {
        if (value == null || depth > MAX_TRAVERSAL_DEPTH) {
            return;
        }
        if (value instanceof ExecutorService executor) {
            if (executor != ForkJoinPool.commonPool()) {
                executors.add(executor);
            }
            return;
        }
        Class<?> type = value.getClass();
        if (!matchesPackage(type, allowedPackagePrefix) || !visitedObjects.add(value)) {
            return;
        }

        for (Class<?> current = type;
                current != null && matchesPackage(current, allowedPackagePrefix);
                current = current.getSuperclass()) {
            boolean inspectStatic = visitedClasses.add(current);
            for (Field field : current.getDeclaredFields()) {
                boolean isStatic = Modifier.isStatic(field.getModifiers());
                if (isStatic && !inspectStatic) {
                    continue;
                }
                if (field.getType().isPrimitive() || !field.trySetAccessible()) {
                    continue;
                }
                Object fieldValue;
                try {
                    fieldValue = field.get(isStatic ? null : value);
                } catch (IllegalAccessException | RuntimeException ignored) {
                    continue;
                }
                inspectFieldValue(
                        fieldValue, allowedPackagePrefix, depth + 1,
                        visitedObjects, visitedClasses, executors
                );
            }
        }
    }

    private static void inspectFieldValue(
            Object fieldValue,
            String allowedPackagePrefix,
            int nextDepth,
            Set<Object> visitedObjects,
            Set<Class<?>> visitedClasses,
            Set<ExecutorService> executors
    ) {
        if (fieldValue == null || nextDepth > MAX_TRAVERSAL_DEPTH) {
            return;
        }
        if (fieldValue instanceof ExecutorService executor) {
            if (executor != ForkJoinPool.commonPool()) {
                executors.add(executor);
            }
            return;
        }
        if (fieldValue instanceof Collection<?> collection) {
            if (!visitedObjects.add(collection)) {
                return;
            }
            for (Object element : collection) {
                collectExecutors(
                        element, allowedPackagePrefix, nextDepth,
                        visitedObjects, visitedClasses, executors
                );
            }
            return;
        }
        if (fieldValue instanceof Map<?, ?> map) {
            if (!visitedObjects.add(map)) {
                return;
            }
            for (Object entryValue : map.values()) {
                collectExecutors(
                        entryValue, allowedPackagePrefix, nextDepth,
                        visitedObjects, visitedClasses, executors
                );
            }
            return;
        }
        collectExecutors(
                fieldValue, allowedPackagePrefix, nextDepth,
                visitedObjects, visitedClasses, executors
        );
    }

    private static boolean matchesPackage(Class<?> type, String allowedPackagePrefix) {
        String name = type.getName();
        return name.startsWith(allowedPackagePrefix);
    }

    private static boolean stopExecutor(ExecutorService executor) {
        if (executor.isTerminated()) {
            return false;
        }
        try {
            executor.shutdownNow();
            executor.awaitTermination(TERMINATION_WAIT_MILLIS, TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }
}
