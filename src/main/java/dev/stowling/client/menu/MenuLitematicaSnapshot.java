package dev.stowling.client.menu;

public record MenuLitematicaSnapshot(
        boolean installed,
        boolean hasSelection,
        int firstX,
        int firstY,
        int firstZ,
        int secondX,
        int secondY,
        int secondZ,
        String message) {

    public static MenuLitematicaSnapshot unavailable(String message) {
        return new MenuLitematicaSnapshot(false, false, 0, 0, 0, 0, 0, 0, message);
    }

    public static MenuLitematicaSnapshot empty(boolean installed, String message) {
        return new MenuLitematicaSnapshot(installed, false, 0, 0, 0, 0, 0, 0, message);
    }

    public static MenuLitematicaSnapshot selected(int firstX, int firstY, int firstZ,
            int secondX, int secondY, int secondZ) {
        return new MenuLitematicaSnapshot(true, true,
                firstX, firstY, firstZ, secondX, secondY, secondZ, "");
    }
}
