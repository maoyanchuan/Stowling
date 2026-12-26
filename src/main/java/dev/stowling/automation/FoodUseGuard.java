package dev.stowling.automation;

public final class FoodUseGuard {
    private boolean active;

    public void begin() {
        active = true;
    }

    public void end() {
        active = false;
    }

    public boolean blocksWorldUse() {
        return active;
    }
}
