package dev.stowling.automation;

import dev.stowling.automation.ShulkerOperationsPort.*;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** Ordered result partition. Only a confirmed temporary placement can create a registration. */
public final class ShulkerPlacementBatch {
    private final PlaceRequest request;
    private final List<PlacedBox> placed = new ArrayList<>();

    public ShulkerPlacementBatch(PlaceRequest request) { this.request = request; }
    public String current() { return request.boxes().get(placed.size()); }
    public boolean complete() { return placed.size() == request.boxes().size(); }

    public void confirmed(ContainerTarget target, Supplier<ShulkerHandle> register) {
        var handle = request.placementMode() == PlacementMode.TEMPORARY ? register.get() : null;
        placed.add(new PlacedBox(current(), target, request.constraints().dimensionId(), handle));
    }

    public PlaceResult finish(boolean stopped, PlacementFailure failure, ContainerTarget pendingClick) {
        var pending = pendingClick == null ? null : new UnconfirmedPlacement(current(), pendingClick,
                request.constraints().dimensionId());
        var status = stopped ? PlaceStatus.STOPPED : pending != null ? PlaceStatus.UNCONFIRMED
                : complete() ? PlaceStatus.PLACED : PlaceStatus.FAILED;
        return new PlaceResult(status, status == PlaceStatus.FAILED ? failure : null, placed, pending,
                request.boxes().subList(placed.size() + (pending == null ? 0 : 1), request.boxes().size()));
    }
}
