package dev.stowling.automation;

import java.util.Objects;

public interface ContainerInspectionPort {
    /** Independent read session for a series of inspections. */
    default ContainerInspectionPort openReadSession() {
        return this;
    }

    ContainerInspectionResult startInspection(ContainerTarget target);

    ContainerInspectionResult pollInspection();

    /** Called on the client tick. An issued opening or transfer still needs its normal settlement. */
    default boolean cancelApproach() { return false; }

    void cancelInspection();

    ContainerInspectionPort UNAVAILABLE = new ContainerInspectionPort() {
        @Override
        public ContainerInspectionResult startInspection(
                ContainerTarget target
        ) {
            Objects.requireNonNull(target, "target");
            return ContainerInspectionResult.failed("容器检查组件不可用");
        }

        @Override
        public ContainerInspectionResult pollInspection() {
            return ContainerInspectionResult.failed("容器检查组件不可用");
        }

        @Override
        public void cancelInspection() {
        }
    };
}
