package dev.stowling.client.automation;

import static net.minecraft.world.item.Items.*;
import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.stowling.automation.CraftingRecipeSnapshot.Amount;
import dev.stowling.automation.CraftingRecipeSnapshot.Layout;
import dev.stowling.automation.CraftingRecipeSnapshot.Status;
import dev.stowling.automation.WorkstationType;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientRecipeContainer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.crafting.*;
import net.minecraft.world.item.crafting.display.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.FuelValues;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

class ClientCraftingRecipesTest {
    private Minecraft client;
    private ClientRecipeBook book;
    private RecipeLevel level;
    private ClientCraftingRecipes query;

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
    }

    // Only world recipes and the player's unlocked book exist. No menu, inventory or game mode is installed.
    private static class RecipeLevel extends ClientLevel {
        private RecipeAccess recipes;
        private RegistryAccess registries;
        private FuelValues fuels;
        private RecipeLevel() { super(null, null, Level.OVERWORLD, null, 0, 0, null, false, 0L, 0); }
        @Override public RecipeAccess recipeAccess() { return recipes; }
        @Override public RegistryAccess registryAccess() { return registries; }
        @Override public FuelValues fuelValues() { return fuels; }
    }

    private static <T> T allocate(Class<T> type) throws ReflectiveOperationException {
        var field = Unsafe.class.getDeclaredField("theUnsafe");
        field.setAccessible(true);
        return type.cast(((Unsafe) field.get(null)).allocateInstance(type));
    }

    private void connect() throws ReflectiveOperationException {
        level = allocate(RecipeLevel.class);
        level.recipes = new ClientRecipeContainer(Map.of(), SelectableRecipe.SingleInputSet.empty());
        level.registries = RegistryAccess.EMPTY;
        level.fuels = allocate(FuelValues.class);
        client.level = level;
        client.player = allocate(LocalPlayer.class);
        book = new ClientRecipeBook();
        var field = LocalPlayer.class.getDeclaredField("recipeBook");
        field.setAccessible(true);
        field.set(client.player, book);
    }

    @BeforeEach
    void setup() throws ReflectiveOperationException {
        client = allocate(Minecraft.class);
        connect();
        query = new ClientCraftingRecipes(client);
    }

    private void unlock(int id, RecipeDisplay display, Optional<List<Ingredient>> requirements) {
        book.add(new RecipeDisplayEntry(new RecipeDisplayId(id), display, OptionalInt.empty(),
                RecipeBookCategories.CRAFTING_MISC, requirements));
        book.rebuildCollections();
    }

    private static SlotDisplay stack(Item item, int count) {
        return new SlotDisplay.ItemStackSlotDisplay(new ItemStackTemplate(item, count));
    }

    private static RecipeDisplay shapeless(List<SlotDisplay> inputs, SlotDisplay output) {
        return new ShapelessCraftingRecipeDisplay(inputs, output, new SlotDisplay.ItemSlotDisplay(CRAFTING_TABLE));
    }

    private void stoneSync(Item product, int count) {
        var entry = new SelectableRecipe.SingleInputEntry<StonecutterRecipe>(Ingredient.of(STONE, ANDESITE),
                new SelectableRecipe<>(stack(product, count), Optional.empty()));
        level.recipes = new ClientRecipeContainer(Map.of(), new SelectableRecipe.SingleInputSet<>(List.of(entry)));
    }

    @Test
    void stonecuttingReadsSyncedAlternativesAndYieldWithoutOpeningAMenu() {
        stoneSync(STONE_SLAB, 2);
        var result = query.snapshot().find("minecraft:stone_slab");
        assertEquals(Status.KNOWN, result.status());
        var cut = result.candidates().getFirst();
        assertEquals(WorkstationType.STONECUTTER, cut.layout().workstation());
        assertEquals(Set.of(0), cut.cells().keySet());
        assertEquals(Map.of("minecraft:stone", Optional.empty(), "minecraft:andesite", Optional.empty()),
                cut.cells().get(0).alternatives());
        assertEquals(new Amount("minecraft:stone_slab", 2), cut.result());
        assertNull(client.gui);
        assertNull(client.player.containerMenu);
    }

    @Test
    void unlockedBookKeepsShapeTagChoicesConditionalRemaindersAndShapelessRecipes() {
        var items = new MappedRegistry<Item>(Registries.ITEM, Lifecycle.stable());
        var oak = items.register(OAK_PLANKS.builtInRegistryHolder().key(), OAK_PLANKS, RegistrationInfo.BUILT_IN);
        var birch = items.register(BIRCH_PLANKS.builtInRegistryHolder().key(), BIRCH_PLANKS, RegistrationInfo.BUILT_IN);
        oak.bindComponents(OAK_PLANKS.builtInRegistryHolder().components());
        birch.bindComponents(BIRCH_PLANKS.builtInRegistryHolder().components());
        items.bindTags(Map.of(ItemTags.PLANKS, List.of(oak, birch)));
        items.freeze();
        level.registries = new RegistryAccess.ImmutableRegistryAccess(List.of(items));
        var planks = Ingredient.of(items.getOrThrow(ItemTags.PLANKS));
        var liquid = Ingredient.of(MILK_BUCKET, WHEAT);
        var info = new Recipe.CommonInfo(false);
        var category = new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, "");
        var shaped = new ShapedRecipe(info, category, ShapedRecipePattern.of(Map.of('P', planks, 'L', liquid),
                "P ", "LP"), new ItemStackTemplate(CAKE));
        var shapeless = new ShapelessRecipe(info, category, new ItemStackTemplate(STICK, 4), List.of(planks));

        assertEquals(Status.NO_KNOWN_PLAN, query.snapshot().find("minecraft:cake").status());
        unlock(0, shaped.display().getFirst(), Optional.of(shaped.placementInfo().ingredients()));
        unlock(1, shapeless.display().getFirst(), Optional.of(shapeless.placementInfo().ingredients()));
        var snapshot = query.snapshot();
        assertTrue(snapshot.skipped().isEmpty(), snapshot.skipped().toString());
        var cake = snapshot.find("minecraft:cake").candidates().getFirst();
        assertEquals(Layout.SHAPED, cake.layout());
        assertEquals(2, cake.width());
        assertEquals(2, cake.height());
        assertEquals(Set.of(0, 3, 4), cake.cells().keySet());
        assertEquals(Set.of("minecraft:oak_planks", "minecraft:birch_planks"), cake.cells().get(0).alternatives().keySet());
        assertEquals(cake.cells().get(0), cake.cells().get(4));
        assertEquals(Map.of("minecraft:milk_bucket", Optional.of(new Amount("minecraft:bucket", 1)),
                "minecraft:wheat", Optional.empty()), cake.cells().get(3).alternatives());
        var sticks = snapshot.find("minecraft:stick").candidates().getFirst();
        assertEquals(Layout.SHAPELESS, sticks.layout());
        assertEquals(4, sticks.result().count());
        assertEquals(cake.cells().get(0), sticks.cells().get(0));
        items.prepareTagReload(new TagLoader.LoadResult<>(Registries.ITEM, Map.of(ItemTags.PLANKS, List.of(birch)))).apply();
        assertFalse(query.isCurrent(snapshot));
        assertEquals(Set.of("minecraft:birch_planks"),
                query.snapshot().find("minecraft:stick").candidates().getFirst().cells().get(0).alternatives().keySet());
    }

    @Test
    void fixedComponentIdentitiesRemainDistinctFromPlainStacks() {
        var input = new ItemStack(PAPER);
        input.set(DataComponents.MAX_STACK_SIZE, 16);
        var output = new ItemStack(BOOK, 2);
        output.set(DataComponents.MAX_STACK_SIZE, 8);
        var shownInput = new SlotDisplay.ItemStackSlotDisplay(ItemStackTemplate.fromNonEmptyStack(input));
        var shownOutput = new SlotDisplay.ItemStackSlotDisplay(ItemStackTemplate.fromNonEmptyStack(output));
        unlock(7, shapeless(List.of(shownInput), shownOutput), Optional.of(List.of(Ingredient.of(PAPER))));
        var snapshot = query.snapshot();
        var result = snapshot.find(MinecraftItemIdentity.key(output)).candidates().getFirst();
        assertEquals(Set.of(MinecraftItemIdentity.key(input)), result.cells().get(0).alternatives().keySet());
        assertEquals(2, result.result().count());
        assertEquals(Status.NO_KNOWN_PLAN, snapshot.find("minecraft:book").status());
    }

    @Test
    void missingRequirementsDisplaysAndDynamicProductsExplainEachSkip() {
        var ingredient = Ingredient.of(PAPER);
        var inputs = List.of(ingredient.display());
        var required = Optional.of(List.of(ingredient));
        unlock(0, shapeless(inputs, stack(BOOK, 1)), Optional.empty());
        unlock(1, shapeless(List.of(SlotDisplay.Empty.INSTANCE), stack(BOOK, 1)), required);
        unlock(2, shapeless(inputs, stack(FIREWORK_ROCKET, 3)), required);
        unlock(3, shapeless(inputs, new SlotDisplay.DyedSlotDemo(stack(DYE.red(), 1), stack(LEATHER_BOOTS, 1))), required);
        unlock(4, shapeless(inputs, new SlotDisplay.Composite(List.of(stack(BOOK, 1), stack(MAP, 1)))), required);
        unlock(5, shapeless(inputs, stack(ENCHANTED_BOOK, 1)), required);
        var named = new ItemStack(NAME_TAG);
        named.set(DataComponents.CUSTOM_NAME, Component.literal("Alex"));
        unlock(6, shapeless(inputs, new SlotDisplay.ItemStackSlotDisplay(ItemStackTemplate.fromNonEmptyStack(named))), required);
        unlock(7, shapeless(inputs, stack(MAP, 1)), Optional.of(List.of(Ingredient.of(STONE))));
        var transmute = new TransmuteRecipe(new Recipe.CommonInfo(false),
                new CraftingRecipe.CraftingBookInfo(CraftingBookCategory.MISC, ""), Ingredient.of(BUNDLE),
                Ingredient.of(DYE.red()), TransmuteRecipe.DEFAULT_MATERIAL_COUNT, new ItemStackTemplate(DYED_BUNDLE.red()), false);
        unlock(8, transmute.display().getFirst(), Optional.of(transmute.placementInfo().ingredients()));

        var snapshot = query.snapshot();
        assertTrue(snapshot.recipes().isEmpty());
        assertEquals(9, snapshot.skipped().size());
        var reasons = snapshot.skipped().stream().map(entry -> entry.reason()).toList();
        for (String detail : List.of("必需条件", "缺少原料格", "烟花", "染色", "唯一固定", "附魔", "名称", "条件不符", "继承")) {
            assertTrue(reasons.stream().anyMatch(reason -> reason.contains(detail)), detail);
        }
        assertEquals(2, snapshot.find("minecraft:book").skipped().size());
        assertEquals(Status.NO_KNOWN_PLAN, snapshot.find("minecraft:book").status());
        assertEquals("当前无已知方案", snapshot.find("minecraft:diamond").status().message());
    }

    @Test
    void sameDisplayNumberIsReparsedAfterBookSyncStoneSyncAndReconnect() throws ReflectiveOperationException {
        var wood = Ingredient.of(OAK_LOG);
        var inputs = List.of(wood.display());
        var required = Optional.of(List.of(wood));
        unlock(42, shapeless(inputs, stack(OAK_PLANKS, 4)), required);
        var original = query.snapshot();
        assertTrue(query.isCurrent(original));
        unlock(42, shapeless(inputs, stack(STICK, 2)), required);
        assertFalse(query.isCurrent(original));
        var replaced = query.snapshot();
        assertEquals(original.session(), replaced.session());
        assertEquals(Status.NO_KNOWN_PLAN, replaced.find("minecraft:oak_planks").status());
        assertEquals(2, replaced.find("minecraft:stick").candidates().getFirst().result().count());
        assertEquals(Status.KNOWN, original.find("minecraft:oak_planks").status());
        stoneSync(STONE_SLAB, 2);
        assertFalse(query.isCurrent(replaced));
        var stone = query.snapshot();
        stoneSync(STONE_SLAB, 2);
        assertFalse(query.isCurrent(stone));
        var beforeReconnect = query.snapshot();
        assertEquals(stone.session(), beforeReconnect.session());
        RecipeLevel otherWorld = allocate(RecipeLevel.class);
        otherWorld.recipes = level.recipes;
        otherWorld.registries = level.registries;
        otherWorld.fuels = level.fuels;
        client.level = otherWorld;
        assertFalse(query.isCurrent(beforeReconnect));
        var beforeLogin = query.snapshot();
        assertNotEquals(beforeReconnect.session(), beforeLogin.session());
        connect();
        unlock(42, shapeless(inputs, stack(STICK, 2)), required);
        assertFalse(query.isCurrent(beforeLogin));
        assertNotEquals(beforeLogin.session(), query.snapshot().session());
        assertTrue(query.snapshot().generation() > beforeReconnect.generation());
        assertEquals(Status.NO_KNOWN_PLAN, query.snapshot().find("minecraft:stone_slab").status());
    }
}
