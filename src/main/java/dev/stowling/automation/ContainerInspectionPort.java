package dev.stowling.automation;

import java.util.Objects;

public interface ContainerInspectionPort {
    default ContainerInspectionPort withOnDemandHand() {
        return this;
    }

    /** Refresh-owned session: reuse the safe hand and reachable position until canceled. */
    default ContainerInspectionPort openReadSession() {
        return this;
    }

    ContainerInspectionResult startInspection(ContainerTarget target);

    default ContainerInspectionResult startInspection(ContainerTarget target,
            boolean tightApproach) {
        return startInspection(target);
    }

    ContainerInspectionResult pollInspection();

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
