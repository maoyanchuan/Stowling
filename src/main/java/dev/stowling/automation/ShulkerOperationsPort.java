package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionStage;

/** Requests run on the client thread. The scheduler drives the operation until its single result. */
public interface ShulkerOperationsPort {
    SiteCheckResult checkPlacementAvailability(SiteCheckRequest request);
    CompletionStage<PlaceResult> place(PlaceRequest request);
    CompletionStage<RecoverResult> recover(RecoverRequest request);

    enum PlacementMode { TEMPORARY, PERSISTENT }
    enum SiteSearchScope { SPECIFIED_AREA, BASELINE, LAYERED }
    enum SiteScoreOrder { PLAYER_AND_ANCHOR, NEAREST_ANCHOR }
    record FallbackPolicy(List<BlockPosition> positions) {
        public FallbackPolicy { positions = List.copyOf(positions); }
    }
    record PlacementConstraints(String dimensionId, BlockPosition anchor, SiteSearchScope siteSearchScope,
            AreaBounds area, FallbackPolicy fallbackPolicy, SiteScoreOrder siteScoreOrder,
            boolean standBeforePlace, boolean requireSameLevelRecoveryStand, boolean avoidEntities,
            boolean avoidDroppedItems, boolean reselectOnPreClickInvalid,
            Set<BlockPosition> reservedStandPositions, Set<BlockPosition> forbiddenPositions) {
        public PlacementConstraints {
            Objects.requireNonNull(dimensionId);
            Objects.requireNonNull(anchor);
            Objects.requireNonNull(siteSearchScope);
            if (siteSearchScope == SiteSearchScope.SPECIFIED_AREA) Objects.requireNonNull(area);
            Objects.requireNonNull(fallbackPolicy);
            Objects.requireNonNull(siteScoreOrder);
            // Keep legacy callers compatible, but enforce one rule for site checks and placement.
            standBeforePlace = true;
            requireSameLevelRecoveryStand = true;
            reselectOnPreClickInvalid = true;
            reservedStandPositions = Set.copyOf(reservedStandPositions);
            forbiddenPositions = Set.copyOf(forbiddenPositions);
        }
    }
    enum PlacementFailure { NO_VALID_SITE, NO_REACHABLE_STAND, BOX_NOT_AVAILABLE, WORLD_UNAVAILABLE }
    enum Availability { AVAILABLE, UNAVAILABLE }
    record SiteCheckRequest(PlacementConstraints constraints) {}
    record SiteCheckResult(Availability status, PlacementFailure reason) {}
    record PlaceRequest(UUID owner, PlacementMode placementMode, List<String> boxes, PlacementConstraints constraints) {
        public PlaceRequest {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(placementMode);
            Objects.requireNonNull(constraints);
            boxes = List.copyOf(boxes);
            if (boxes.isEmpty()) throw new IllegalArgumentException("boxes is empty");
        }
    }

    /** Snapshot of a registration. Its id stays stable across ownership transfer. */
    record ShulkerHandle(UUID handleId, UUID owner, String dimensionId, BlockPosition position,
            String originalBoxItemKey, Map<String, Integer> expectedContents, BlockPosition verifiedStand,
            boolean recoveryBegun) {
        public ShulkerHandle { expectedContents = Map.copyOf(expectedContents); }
    }
    record PlacedBox(String boxItemKey, ContainerTarget target, String dimensionId, ShulkerHandle handle) {}
    record UnconfirmedPlacement(String boxItemKey, ContainerTarget target, String dimensionId) {}
    enum PlaceStatus { PLACED, FAILED, UNCONFIRMED, STOPPED }
    record PlaceResult(PlaceStatus status, PlacementFailure reason, List<PlacedBox> placed,
            UnconfirmedPlacement unconfirmed, List<String> unplaced) {
        public PlaceResult { placed = List.copyOf(placed); unplaced = List.copyOf(unplaced); }
    }
    record RecoverRequest(List<ShulkerHandle> handles, boolean excludeLockedSlots) {
        public RecoverRequest { handles = List.copyOf(handles); }
    }
    enum RecoveryFailureReason { DROP_NOT_CONFIRMED, PICKUP_SLOT_UNUSABLE, BLOCK_STATE_UNCONFIRMED, DIMENSION_MISMATCH, HOTBAR_FULLY_LOCKED }
    enum RecoverStatus { ALL_RECOVERED, NEED_RECOVERY_SPACE, UNCONFIRMED, STOPPED }
    record RecoveredBox(ShulkerHandle handle, String actualBoxItemKey, Map<String, Integer> contents) {
        public RecoveredBox { contents = Map.copyOf(contents); }
    }
    record RecoverResult(RecoverStatus status, List<RecoveredBox> recoveredItems, ShulkerHandle failedHandle,
            RecoveryFailureReason reason, List<ShulkerHandle> remainingHandles, int requiredFreeSlots) {
        public RecoverResult {
            recoveredItems = List.copyOf(recoveredItems);
            remainingHandles = List.copyOf(remainingHandles);
        }
    }
}
