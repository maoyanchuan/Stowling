package dev.stowling.client.automation;

import dev.stowling.automation.CraftingRecipeSnapshot.Amount;
import dev.stowling.automation.CraftingRecipeSnapshot.Layout;
import dev.stowling.automation.CraftingRecipeSnapshot.Recipe;
import dev.stowling.automation.CraftingRecipeSnapshot.Skipped;
import dev.stowling.automation.CraftingRecipeSnapshot.Slot;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.client.gui.screens.recipebook.RecipeCollection;
import net.minecraft.core.component.DataComponents;
import net.minecraft.util.context.ContextMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeAccess;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;

final class CraftingRecipeReader {
    final List<Recipe> recipes = new ArrayList<>();
    final List<Skipped> skipped = new ArrayList<>();

    void read(List<RecipeCollection> book, RecipeAccess synced, ContextMap context) {
        for (var collection : book) {
            for (var entry : collection.getRecipes()) {
                if (entry.display() instanceof ShapedCraftingRecipeDisplay shaped) {
                    read(Layout.SHAPED, shaped.width(), shaped.height(), shaped.ingredients(),
                            entry.craftingRequirements(), shaped.result(), isTable(shaped.craftingStation(), context), context, entry.id().index());
                } else if (entry.display() instanceof ShapelessCraftingRecipeDisplay shapeless) {
                    int size = shapeless.ingredients().size();
                    read(Layout.SHAPELESS, Math.min(3, size), (size + 2) / 3, shapeless.ingredients(),
                            entry.craftingRequirements(), shapeless.result(), isTable(shapeless.craftingStation(), context), context, entry.id().index());
                }
            }
        }
        for (var cut : synced.stonecutterRecipes().entries()) {
            read(Layout.STONECUTTING, 1, 1, List.of(cut.input().display()), Optional.of(List.of(cut.input())),
                    cut.recipe().optionDisplay(), true, context, null);
        }
    }

    private static boolean isTable(SlotDisplay station, ContextMap context) {
        return (station instanceof SlotDisplay.ItemSlotDisplay || station instanceof SlotDisplay.ItemStackSlotDisplay)
                && station.resolveForFirstStack(context).is(Items.CRAFTING_TABLE);
    }

    private void read(Layout layout, int width, int height, List<SlotDisplay> displays,
            Optional<List<Ingredient>> requirements, SlotDisplay output, boolean knownStation, ContextMap context, Integer displayId) {
        Optional<String> resultKey = Optional.empty();
        try {
            ItemStack product = fixedStack(output, context);
            Amount result = amount(product);
            resultKey = Optional.of(result.itemKey());
            checkProduct(product);
            if (!knownStation) throw new Unavailable("缺少工作台展示条件");
            if (width < 1 || height < 1 || width > 3 || height > 3
                    || (layout == Layout.SHAPED && displays.size() != width * height)) {
                throw new Unavailable("原料展示与 3×3 格的宽高不符");
            }
            var required = requirements.orElseThrow(() -> new Unavailable("缺少制作必需条件"));
            Map<Integer, Slot> cells = new HashMap<>();
            for (int i = 0; i < displays.size(); i++) {
                SlotDisplay display = displays.get(i);
                if (layout == Layout.SHAPED && display instanceof SlotDisplay.Empty) continue;
                if (cells.size() >= required.size()) throw new Unavailable("原料格缺少对应的必需条件");
                int cell = i / width * 3 + i % width;
                cells.put(cell, slot(display, required.get(cells.size()), layout, context));
            }
            if (cells.isEmpty() || cells.size() != required.size()) throw new Unavailable("缺少必需的原料格展示");
            // Vanilla TransmuteRecipe sends the same shapeless display as an ordinary recipe:
            // one source followed by one or more copies of a material, with a fixed-looking output.
            if (layout == Layout.SHAPELESS && displays.size() >= 2
                    && displays.subList(1, displays.size()).stream().allMatch(displays.get(1)::equals)) {
                throw new Unavailable("无序配方展示无法确认成品是否继承原料组件");
            }
            recipes.add(new Recipe(layout, width, height, cells, result, displayId));
        } catch (Unavailable unavailable) {
            skipped.add(new Skipped(layout, resultKey, unavailable.getMessage()));
        }
    }

    private static Slot slot(SlotDisplay display, Ingredient requirement, Layout layout, ContextMap context)
            throws Unavailable {
        Map<String, Optional<Amount>> alternatives = new HashMap<>();
        Set<Item> shown = new HashSet<>();
        collect(display, requirement, layout, context, Optional.empty(), alternatives, shown);
        var requiredItems = requirement.items().map(holder -> holder.value()).collect(Collectors.toSet());
        if (!shown.equals(requiredItems)) throw new Unavailable("原料展示与必需条件的候选物品不一致");
        return new Slot(alternatives);
    }

    private static void collect(SlotDisplay display, Ingredient requirement, Layout layout, ContextMap context,
            Optional<Amount> explicitReturn, Map<String, Optional<Amount>> alternatives, Set<Item> shown)
            throws Unavailable {
        if (display instanceof SlotDisplay.Composite group) {
            if (group.contents().isEmpty()) throw new Unavailable("原料格没有候选物品");
            for (SlotDisplay option : group.contents()) {
                collect(option, requirement, layout, context, explicitReturn, alternatives, shown);
            }
            return;
        }
        if (display instanceof SlotDisplay.WithRemainder withReturn) {
            var remainder = amount(fixedStack(withReturn.remainder(), context));
            collect(withReturn.input(), requirement, layout, context, Optional.of(remainder), alternatives, shown);
            return;
        }
        if (!(display instanceof SlotDisplay.ItemSlotDisplay || display instanceof SlotDisplay.ItemStackSlotDisplay
                || display instanceof SlotDisplay.TagSlotDisplay)) {
            throw new Unavailable(display instanceof SlotDisplay.Empty ? "缺少原料格展示" : "原料含动态展示或组件条件");
        }
        List<ItemStack> stacks = display.resolveForStacks(context);
        if (stacks.isEmpty()) throw new Unavailable("原料格没有候选物品");
        for (var stack : stacks) {
            if (stack.isEmpty() || stack.getCount() != 1 || !requirement.test(stack)) {
                throw new Unavailable("原料展示与必需条件不符");
            }
            shown.add(stack.getItem());
            var remainder = layout == Layout.STONECUTTING ? Optional.<Amount>empty() : explicitReturn.or(() ->
                    Optional.ofNullable(stack.getItem().getCraftingRemainder()).map(template -> amount(template.create())));
            var previous = alternatives.put(MinecraftItemIdentity.key(stack), remainder);
            if (previous != null && !previous.equals(remainder)) throw new Unavailable("同一原料的返还物不固定");
        }
    }

    private static ItemStack fixedStack(SlotDisplay display, ContextMap context) throws Unavailable {
        if (display instanceof SlotDisplay.DyedSlotDemo) throw new Unavailable("染色结果取决于原料");
        if (display instanceof SlotDisplay.WithAnyPotion || display instanceof SlotDisplay.OnlyWithComponent
                || display instanceof SlotDisplay.SmithingTrimDemoSlotDisplay) {
            throw new Unavailable("结果取决于原料组件");
        }
        if (!(display instanceof SlotDisplay.ItemSlotDisplay || display instanceof SlotDisplay.ItemStackSlotDisplay)) {
            throw new Unavailable("展示未指定唯一固定的产物");
        }
        var stack = display.resolveForFirstStack(context);
        if (stack.isEmpty()) throw new Unavailable("产物展示为空");
        return stack;
    }

    private static void checkProduct(ItemStack product) throws Unavailable {
        if (product.is(Items.FIREWORK_ROCKET) || product.is(Items.FIREWORK_STAR)) throw new Unavailable("烟花配方");
        if (product.has(DataComponents.CUSTOM_NAME)) throw new Unavailable("成品含自定义名称");
        if (product.has(DataComponents.DYED_COLOR)) throw new Unavailable("成品含染色组件");
        if (product.isEnchanted() || product.has(DataComponents.STORED_ENCHANTMENTS)) {
            throw new Unavailable("成品含附魔组件");
        }
    }

    private static Amount amount(ItemStack stack) {
        return new Amount(MinecraftItemIdentity.key(stack), stack.getCount());
    }

    private static final class Unavailable extends Exception {
        Unavailable(String reason) {
            super(reason);
        }
    }
}
