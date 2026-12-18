package dev.stowling.v2.runtime.modules;

/** A task can forward lifecycle events. It cannot see a module's working plan or inventory. */
public abstract class GoalExecution implements TaskModuleExecutor {
    private final TaskModuleExecutor execution;

    protected GoalExecution(TaskModuleExecutor execution) {
        this.execution = java.util.Objects.requireNonNull(execution, "业务模块未提供执行能力");
    }

    public final TaskModuleResult start() { return execution.start(); }
    public final TaskModuleResult tick() { return execution.tick(); }
    public final void requestStop() { execution.requestStop(); }
    public final boolean safeToStop() { return execution.safeToStop(); }
    public final void cancel() { execution.cancel(); }

    public abstract static class Pausable extends GoalExecution implements Yieldable {
        private final Yieldable execution;

        protected Pausable(Yieldable execution) {
            super(execution);
            this.execution = execution;
        }

        public final void requestYield(boolean immediate) { execution.requestYield(immediate); }
        public final boolean yielded() { return execution.yielded(); }
        public final void resumeTurn() { execution.resumeTurn(); }
        public final void resumeAfterFood() { execution.resumeAfterFood(); }
        public final int delayTicks() { return execution.delayTicks(); }
        public final boolean restartOnResume() { return execution.restartOnResume(); }
    }
}
