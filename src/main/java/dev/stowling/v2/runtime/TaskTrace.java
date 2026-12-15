package dev.stowling.v2.runtime;

import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Client-thread scope also reaches nested Minecraft operations without passing task context. */
public final class TaskTrace {
    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    private TaskTrace() {
    }

    public static <T> T within(TaskDiagnosticLog log, UUID owner, String phase, String step,
            String module, Supplier<T> operation) {
        Context parent = CURRENT.get();
        return within(log, owner, phase, step, module, parent == null ? null : parent.report, operation);
    }

    public static <T> T within(TaskDiagnosticLog log, UUID owner, String phase, String step,
            String module, Consumer<String> report, Supplier<T> operation) {
        if (log == null) return operation.get();
        Context previous = CURRENT.get();
        CURRENT.set(new Context(log, owner, phase, step, module, report));
        try {
            return operation.get();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    public static void event(String kind, String operation, String details) {
        event(kind, operation, details, 0, true);
    }

    public static void event(String kind, String operation, String details, long elapsedMillis,
            boolean repeatable) {
        Context context = CURRENT.get();
        if (context == null) return;
        context.log.append(context.owner, context.phase, context.step, context.module,
                kind, operation, details, elapsedMillis, repeatable);
    }

    /** Only report completed stages and confirmed quantities, never intent or polling messages. */
    public static void milestone(String message) {
        Context context = CURRENT.get();
        if (context != null && context.report != null) context.report.accept(message);
    }

    public static boolean active() {
        return CURRENT.get() != null;
    }

    private record Context(TaskDiagnosticLog log, UUID owner, String phase, String step,
            String module, Consumer<String> report) {
    }
}
