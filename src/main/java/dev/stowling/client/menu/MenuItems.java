package dev.stowling.client.menu;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

final class MenuItems {
    private static final Pattern SETBLOCK_PREFIX = Pattern.compile(
            "^\\s*/setblock\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SETBLOCK_COORDS = Pattern.compile(
            "^\\s*/setblock[ \\t]+([+-]?\\d+)[ \\t]+([+-]?\\d+)[ \\t]+([+-]?\\d+)(?=\\s|$)",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NUMBER_TOKEN = Pattern.compile(
            "[+-]?(?:\\d+(?:\\.\\d+)?|\\.\\d+)");

    private MenuItems() {}

    static ItemStack stackForId(String itemId) {
        if (itemId == null || itemId.isBlank()) {
            return ItemStack.EMPTY;
        }
        var id = Identifier.tryParse(itemId.strip());
        if (id == null) {
            return ItemStack.EMPTY;
        }
        return BuiltInRegistries.ITEM.getOptional(id)
                .map(Item::getDefaultInstance)
                .orElse(ItemStack.EMPTY);
    }

    static BlockPos playerFeet(Minecraft minecraft) {
        if (minecraft == null || minecraft.player == null) {
            return null;
        }
        return minecraft.player.blockPosition();
    }

    static String currentDimension(Minecraft minecraft) {
        if (minecraft == null || minecraft.level == null) {
            return "";
        }
        return minecraft.level.dimension().identifier().toString();
    }

    static BlockPos crosshairBlock(Minecraft minecraft) {
        if (minecraft == null) {
            return null;
        }
        if (minecraft.hitResult instanceof BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK) {
            return hit.getBlockPos();
        }
        return null;
    }

    static int[] parseCoordinateTriple(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        if (SETBLOCK_PREFIX.matcher(raw).find()) {
            var matcher = SETBLOCK_COORDS.matcher(raw);
            if (!matcher.find()) {
                return null;
            }
            return parseThreeInts(matcher.group(1), matcher.group(2), matcher.group(3));
        }
        List<String> tokens = new ArrayList<>();
        var matcher = NUMBER_TOKEN.matcher(raw);
        while (matcher.find()) {
            tokens.add(matcher.group());
            if (tokens.size() > 3) {
                return null;
            }
        }
        if (tokens.size() != 3) {
            return null;
        }
        return parseThreeInts(tokens.get(0), tokens.get(1), tokens.get(2));
    }

    private static int[] parseThreeInts(String first, String second, String third) {
        try {
            int x = Integer.parseInt(first);
            int y = Integer.parseInt(second);
            int z = Integer.parseInt(third);
            return new int[] {x, y, z};
        } catch (NumberFormatException error) {
            return null;
        }
    }
}
