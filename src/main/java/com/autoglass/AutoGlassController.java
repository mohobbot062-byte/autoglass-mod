package com.autoglass;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import net.minecraft.client.gui.screen.recipebook.RecipeResultCollection;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.recipebook.ClientRecipeBook;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.recipe.NetworkRecipeId;
import net.minecraft.recipe.RecipeDisplayEntry;
import net.minecraft.recipe.display.SlotDisplayContexts;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
import net.minecraft.util.context.ContextParameterMap;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradeOfferList;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

public class AutoGlassController {

    private enum State {
        IDLE,
        DECIDE_NEXT,

        // Shop: /shop -> Blocks (Oak Log) -> Glass -> +32 -> Click to purchase (Paper)
        OPEN_SHOP,
        WAIT_SHOP_MENU,
        WAIT_BLOCKS_MENU,
        WAIT_BUYING_GLASS,

        // Fast Crafting Table: Recipe Book Shift+Click -> Shift+Left-Click Output
        CLOSE_BEFORE_CRAFT,
        OPEN_CRAFTING_TABLE,
        WAIT_CRAFTING_SCREEN,
        CRAFT_STEP,
        CRAFT_TAKE_OUTPUT,

        // Rapid Villager Trade: Select (Space) -> Shift+Left-Click Output (repeat rapidly)
        CLOSE_BEFORE_VILLAGER,
        OPEN_VILLAGER,
        WAIT_VILLAGER_SCREEN,
        VILLAGER_SELECT_TRADE,
        VILLAGER_TAKE_OUTPUT,

        // Deposit Emerald Blocks into Single Chest on the left
        CLOSE_BEFORE_CHEST,
        OPEN_CHEST,
        WAIT_CHEST_SCREEN,
        DEPOSIT_CHEST_STEP,
        FACE_VILLAGER_AFTER_CHEST
    }

    private enum CraftMode {
        GLASS_PANES,
        EMERALD_BLOCKS
    }

    private record QueuedClick(int slotId, int button, SlotActionType actionType) {}

    // Shop GUI click delay (3 ticks = 150ms, safe for shop plugins)
    private static final int SHOP_CLICK_DELAY_TICKS = 3;
    // Ultra-fast Crafting Book & Villager trade delays (1-2 ticks)
    private static final int FAST_CRAFT_DELAY_TICKS = 2;
    private static final int FAST_TRADE_DELAY_TICKS = 1;
    private static final int WAIT_TIMEOUT_TICKS = 60;

    // Target Glass to buy per restock (192 = 3 stacks -> 512 Glass Panes = 8 stacks)
    private static final int TARGET_GLASS_STOCK = 192;
    // Compress Emeralds into Emerald Blocks once we reach 3 stacks (192 Emeralds)
    private static final int EMERALD_COMPRESS_THRESHOLD = 192;

    private boolean running = false;
    private State state = State.IDLE;
    private CraftMode craftMode = CraftMode.GLASS_PANES;

    private int cooldownTicks = 0;
    private int stateTicks = 0;
    private int villagerRestockWaitTicks = 0;
    private int selectedTradeIndex = -1;

    private final Deque<QueuedClick> fallbackCraftQueue = new ArrayDeque<>();

    public boolean isRunning() {
        return running;
    }

    public void start(MinecraftClient client) {
        running = true;
        state = State.DECIDE_NEXT;
        cooldownTicks = 1;
        stateTicks = 0;
        villagerRestockWaitTicks = 0;
        selectedTradeIndex = -1;
        fallbackCraftQueue.clear();
        sendChat(client, "[AutoGlass] ON (Fast Mode) - Press Numpad 9 to stop.", Formatting.GREEN);
    }

    public void stop(MinecraftClient client, boolean notify) {
        running = false;
        state = State.IDLE;
        cooldownTicks = 0;
        stateTicks = 0;
        villagerRestockWaitTicks = 0;
        fallbackCraftQueue.clear();
        if (client.player != null && client.currentScreen != null) {
            client.player.closeHandledScreen();
        }
        if (notify) {
            sendChat(client, "[AutoGlass] OFF - Stopped.", Formatting.RED);
        }
    }

    public void tick(MinecraftClient client) {
        if (!running) return;
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null || client.interactionManager == null) {
            stop(client, false);
            return;
        }
        if (!player.isAlive()) {
            stop(client, true);
            return;
        }

        if (villagerRestockWaitTicks > 0) {
            villagerRestockWaitTicks--;
        }

        if (cooldownTicks > 0) {
            cooldownTicks--;
            return;
        }

        stateTicks++;

        switch (state) {
            case DECIDE_NEXT -> handleDecideNext(client, player);

            // ---- SHOP ----
            case OPEN_SHOP -> {
                if (client.currentScreen != null) {
                    player.closeHandledScreen();
                }
                sendShopCommand(client);
                transition(State.WAIT_SHOP_MENU, 6);
            }
            case WAIT_SHOP_MENU -> handleShopMenu(client);
            case WAIT_BLOCKS_MENU -> handleBlocksMenu(client);
            case WAIT_BUYING_GLASS -> handleBuyingGlass(client, player);

            // ---- FAST CRAFTING TABLE ----
            case CLOSE_BEFORE_CRAFT -> {
                if (client.currentScreen != null) {
                    player.closeHandledScreen();
                }
                transition(State.OPEN_CRAFTING_TABLE, 3);
            }
            case OPEN_CRAFTING_TABLE -> handleOpenCraftingTable(client, player);
            case WAIT_CRAFTING_SCREEN -> {
                if (client.currentScreen instanceof CraftingScreen && player.currentScreenHandler instanceof CraftingScreenHandler) {
                    fallbackCraftQueue.clear();
                    transition(State.CRAFT_STEP, 2);
                } else if (stateTicks > WAIT_TIMEOUT_TICKS) {
                    transition(State.OPEN_CRAFTING_TABLE, 4);
                }
            }
            case CRAFT_STEP -> handleCraftStep(client, player);
            case CRAFT_TAKE_OUTPUT -> handleCraftTakeOutput(client, player);

            // ---- RAPID VILLAGER TRADING ----
            case CLOSE_BEFORE_VILLAGER -> {
                if (client.currentScreen != null) {
                    player.closeHandledScreen();
                }
                transition(State.OPEN_VILLAGER, 3);
            }
            case OPEN_VILLAGER -> handleOpenVillager(client, player);
            case WAIT_VILLAGER_SCREEN -> {
                if (client.currentScreen instanceof MerchantScreen && player.currentScreenHandler instanceof MerchantScreenHandler) {
                    transition(State.VILLAGER_SELECT_TRADE, 2);
                } else if (stateTicks > WAIT_TIMEOUT_TICKS) {
                    transition(State.DECIDE_NEXT, 4);
                }
            }
            case VILLAGER_SELECT_TRADE -> handleVillagerSelectTrade(client, player);
            case VILLAGER_TAKE_OUTPUT -> handleVillagerTakeOutput(client, player);

            // ---- CHEST ----
            case CLOSE_BEFORE_CHEST -> {
                if (client.currentScreen != null) {
                    player.closeHandledScreen();
                }
                transition(State.OPEN_CHEST, 3);
            }
            case OPEN_CHEST -> handleOpenChest(client, player);
            case WAIT_CHEST_SCREEN -> {
                if (client.currentScreen instanceof GenericContainerScreen && player.currentScreenHandler instanceof GenericContainerScreenHandler) {
                    transition(State.DEPOSIT_CHEST_STEP, 3);
                } else if (stateTicks > WAIT_TIMEOUT_TICKS) {
                    transition(State.OPEN_CHEST, 4);
                }
            }
            case DEPOSIT_CHEST_STEP -> handleDepositChest(client, player);
            case FACE_VILLAGER_AFTER_CHEST -> {
                VillagerEntity villager = findNearbyVillager(client, player, 5.0);
                if (villager != null) {
                    lookAt(player, villager.getEyePos());
                }
                transition(State.DECIDE_NEXT, 3);
            }

            default -> state = State.DECIDE_NEXT;
        }
    }

    private void handleDecideNext(MinecraftClient client, ClientPlayerEntity player) {
        int glass = countInventoryItem(player, Items.GLASS);
        int panes = countInventoryItem(player, Items.GLASS_PANE);
        int emeralds = countInventoryItem(player, Items.EMERALD);
        int emeraldBlocks = countInventoryItem(player, Items.EMERALD_BLOCK);
        int empty = countEmptySlots(player);

        // 1. Deposit crafted Emerald Blocks into the left single chest
        if (emeraldBlocks > 0 && (emeralds < 9 || empty <= 2)) {
            transition(State.CLOSE_BEFORE_CHEST, 1);
            return;
        }

        // 2. Compress Emeralds into Emerald Blocks once we have 3+ stacks (192+)
        if (emeralds >= EMERALD_COMPRESS_THRESHOLD || (emeralds >= 9 && empty <= 3)) {
            craftMode = CraftMode.EMERALD_BLOCKS;
            transition(State.CLOSE_BEFORE_CRAFT, 1);
            return;
        }

        // 3. Trade Glass Panes with Cartographer Villager
        if (panes >= 16 && villagerRestockWaitTicks == 0) {
            transition(State.CLOSE_BEFORE_VILLAGER, 1);
            return;
        }

        // 4. Craft Glass -> Glass Panes
        if (glass >= 6 && empty >= 3) {
            craftMode = CraftMode.GLASS_PANES;
            transition(State.CLOSE_BEFORE_CRAFT, 1);
            return;
        }

        // 5. Buy Glass from /shop
        if (glass < 6 && panes < 16 && empty >= 4) {
            transition(State.OPEN_SHOP, 1);
            return;
        }

        // 6. If waiting on villager restock, compress any leftover emeralds & deposit
        if (villagerRestockWaitTicks > 0) {
            if (emeralds >= 9) {
                craftMode = CraftMode.EMERALD_BLOCKS;
                transition(State.CLOSE_BEFORE_CRAFT, 1);
                return;
            }
            if (emeraldBlocks > 0) {
                transition(State.CLOSE_BEFORE_CHEST, 1);
                return;
            }
            cooldownTicks = 10;
            return;
        }

        if (panes > 0) {
            transition(State.CLOSE_BEFORE_VILLAGER, 1);
            return;
        }

        cooldownTicks = 10;
    }

    // ==================== SHOP BUYING ====================

    private void handleShopMenu(MinecraftClient client) {
        GenericContainerScreenHandler handler = getContainerWithTitle(client, "shop menu");
        if (handler == null) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.OPEN_SHOP, 4);
            }
            return;
        }
        int blocksSlot = findContainerSlotByNameOrItem(handler, "blocks", Items.OAK_LOG, 16);
        click(client, handler, blocksSlot, 0, SlotActionType.PICKUP);
        transition(State.WAIT_BLOCKS_MENU, SHOP_CLICK_DELAY_TICKS + 1);
    }

    private void handleBlocksMenu(MinecraftClient client) {
        if (!(client.currentScreen instanceof GenericContainerScreen containerScreen)) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.OPEN_SHOP, 4);
            }
            return;
        }

        String title = client.currentScreen.getTitle().getString().toLowerCase();
        if (title.contains("shop menu")) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.WAIT_SHOP_MENU, 3);
            }
            return;
        }
        if (title.contains("buying")) {
            transition(State.WAIT_BUYING_GLASS, 2);
            return;
        }

        GenericContainerScreenHandler handler = containerScreen.getScreenHandler();
        int glassSlot = findContainerSlotByItem(handler, Items.GLASS, -1);
        if (glassSlot == -1) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.OPEN_SHOP, 4);
            }
            return;
        }

        click(client, handler, glassSlot, 0, SlotActionType.PICKUP);
        transition(State.WAIT_BUYING_GLASS, SHOP_CLICK_DELAY_TICKS + 1);
    }

    private void handleBuyingGlass(MinecraftClient client, ClientPlayerEntity player) {
        GenericContainerScreenHandler handler = getContainerWithTitle(client, "buying");
        if (handler == null) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.DECIDE_NEXT, 4);
            }
            return;
        }

        int currentGlassInInv = countInventoryItem(player, Items.GLASS);
        int empty = countEmptySlots(player);

        if (currentGlassInInv >= TARGET_GLASS_STOCK || empty <= 10) {
            player.closeHandledScreen();
            craftMode = CraftMode.GLASS_PANES;
            transition(State.OPEN_CRAFTING_TABLE, 3);
            return;
        }

        int centerGlassSlot = findContainerSlotByItem(handler, Items.GLASS, 22);
        int selectedQty = handler.getSlot(centerGlassSlot).getStack().getCount();

        if (selectedQty < 32) {
            int plus32Slot = findPlus32Slot(handler, 25);
            click(client, handler, plus32Slot, 0, SlotActionType.PICKUP);
            cooldownTicks = SHOP_CLICK_DELAY_TICKS;
            return;
        }

        int purchaseSlot = findContainerSlotByItem(handler, Items.PAPER, 13);
        click(client, handler, purchaseSlot, 0, SlotActionType.PICKUP);
        cooldownTicks = SHOP_CLICK_DELAY_TICKS;
        stateTicks = 0;
    }

    // ==================== FAST CRAFTING (RECIPE BOOK SHIFT+CLICK) ====================

    private void handleOpenCraftingTable(MinecraftClient client, ClientPlayerEntity player) {
        BlockPos found = findNearbyBlock(client, player, Blocks.CRAFTING_TABLE, 4, false);
        if (found != null) {
            lookAt(player, Vec3d.ofCenter(found));
            BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(found), Direction.UP, found, false);
            client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
            transition(State.WAIT_CRAFTING_SCREEN, 4);
        } else {
            sendChat(client, "[AutoGlass] Crafting Table not found nearby! Stopping.", Formatting.RED);
            stop(client, false);
        }
    }

    private void handleCraftStep(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof CraftingScreenHandler handler)) {
            transition(State.OPEN_CRAFTING_TABLE, 4);
            return;
        }

        // If manual fallback queue has pending clicks, execute them quickly
        if (!fallbackCraftQueue.isEmpty()) {
            QueuedClick next = fallbackCraftQueue.poll();
            click(client, handler, next.slotId, next.button, next.actionType);
            cooldownTicks = FAST_CRAFT_DELAY_TICKS;
            return;
        }

        // Return cursor stack if holding anything
        if (!handler.getCursorStack().isEmpty()) {
            int emptySlot = findEmptyCraftingInvSlot(handler);
            if (emptySlot != -1) {
                click(client, handler, emptySlot, 0, SlotActionType.PICKUP);
                cooldownTicks = FAST_CRAFT_DELAY_TICKS;
                return;
            }
        }

        // Clear any leftover items in 3x3 crafting grid (slots 1..9)
        for (int i = 1; i <= 9; i++) {
            if (!handler.getSlot(i).getStack().isEmpty()) {
                click(client, handler, i, 0, SlotActionType.QUICK_MOVE);
                cooldownTicks = FAST_CRAFT_DELAY_TICKS;
                return;
            }
        }

        if (craftMode == CraftMode.GLASS_PANES) {
            int glass = countCraftingInvItem(handler, Items.GLASS);
            int empty = countEmptyCraftingInvSlots(handler);

            if (glass < 6 || empty <= 2) {
                transition(State.CLOSE_BEFORE_VILLAGER, 2);
                return;
            }

            // FAST METHOD: Shift+Click Glass Pane in the Recipe Book (fills all 6 slots evenly in 1 packet!)
            NetworkRecipeId recipeId = findRecipeIdForOutput(client, player, Items.GLASS_PANE);
            if (recipeId != null) {
                client.interactionManager.clickRecipe(handler.syncId, recipeId, true);
                transition(State.CRAFT_TAKE_OUTPUT, FAST_CRAFT_DELAY_TICKS);
                return;
            }

            // Fallback (only if recipe isn't unlocked in Recipe Book yet -> crafts once to unlock it!)
            if (queueManualGlassPanes(handler)) {
                fallbackCraftQueue.add(new QueuedClick(0, 0, SlotActionType.QUICK_MOVE));
                cooldownTicks = 1;
                return;
            }
            transition(State.CLOSE_BEFORE_VILLAGER, 2);
        } else {
            // EMERALD_BLOCKS mode
            int emeralds = countCraftingInvItem(handler, Items.EMERALD);
            if (emeralds < 9) {
                transition(State.CLOSE_BEFORE_CHEST, 2);
                return;
            }

            // FAST METHOD: Shift+Click Emerald Block in the Recipe Book (fills all 9 slots evenly in 1 packet!)
            NetworkRecipeId recipeId = findRecipeIdForOutput(client, player, Items.EMERALD_BLOCK);
            if (recipeId != null) {
                client.interactionManager.clickRecipe(handler.syncId, recipeId, true);
                transition(State.CRAFT_TAKE_OUTPUT, FAST_CRAFT_DELAY_TICKS);
                return;
            }

            // Fallback (only if recipe isn't unlocked yet -> crafts once to unlock it!)
            if (queueManualEmeraldBlocks(handler)) {
                fallbackCraftQueue.add(new QueuedClick(0, 0, SlotActionType.QUICK_MOVE));
                cooldownTicks = 1;
                return;
            }
            transition(State.CLOSE_BEFORE_CHEST, 2);
        }
    }

    private void handleCraftTakeOutput(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof CraftingScreenHandler handler)) {
            transition(State.OPEN_CRAFTING_TABLE, 4);
            return;
        }

        // Shift + Left Click on the crafting output slot (slot 0) to craft everything at once!
        click(client, handler, 0, 0, SlotActionType.QUICK_MOVE);
        transition(State.CRAFT_STEP, FAST_CRAFT_DELAY_TICKS);
    }

    private NetworkRecipeId findRecipeIdForOutput(MinecraftClient client, ClientPlayerEntity player, Item outputItem) {
        if (client.world == null) return null;
        ClientRecipeBook recipeBook = player.getRecipeBook();
        ContextParameterMap context = SlotDisplayContexts.createParameters(client.world);
        for (RecipeResultCollection collection : recipeBook.getOrderedResults()) {
            for (RecipeDisplayEntry entry : collection.getAllRecipes()) {
                for (ItemStack stack : entry.getStacks(context)) {
                    if (stack.isOf(outputItem)) {
                        return entry.id();
                    }
                }
            }
        }
        return null;
    }

    private boolean queueManualGlassPanes(CraftingScreenHandler handler) {
        int invSlot = findLargestCraftingInvSlot(handler, Items.GLASS, 6);
        if (invSlot == -1) return false;
        int count = handler.getSlot(invSlot).getStack().getCount();
        fallbackCraftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
        for (int s = 1; s <= 6; s++) {
            fallbackCraftQueue.add(new QueuedClick(s, 1, SlotActionType.PICKUP));
        }
        if (count > 6) {
            fallbackCraftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
        }
        return true;
    }

    private boolean queueManualEmeraldBlocks(CraftingScreenHandler handler) {
        int invSlot = findLargestCraftingInvSlot(handler, Items.EMERALD, 9);
        if (invSlot == -1) return false;
        int count = handler.getSlot(invSlot).getStack().getCount();
        fallbackCraftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
        for (int s = 1; s <= 9; s++) {
            fallbackCraftQueue.add(new QueuedClick(s, 1, SlotActionType.PICKUP));
        }
        if (count > 9) {
            fallbackCraftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
        }
        return true;
    }

    // ==================== RAPID VILLAGER TRADING (SPACE + SHIFT-CLICK LOOP) ====================

    private void handleOpenVillager(MinecraftClient client, ClientPlayerEntity player) {
        VillagerEntity villager = findNearbyVillager(client, player, 5.0);
        if (villager == null) {
            sendChat(client, "[AutoGlass] Villager not found in front of you! Stopping.", Formatting.RED);
            stop(client, false);
            return;
        }
        lookAt(player, villager.getEyePos());
        client.interactionManager.interactEntity(player, villager, Hand.MAIN_HAND);
        transition(State.WAIT_VILLAGER_SCREEN, 4);
    }

    private void handleVillagerSelectTrade(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof MerchantScreenHandler handler)) {
            transition(State.DECIDE_NEXT, 2);
            return;
        }

        TradeOfferList offers = handler.getRecipes();
        if (offers.isEmpty()) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                player.closeHandledScreen();
                transition(State.DECIDE_NEXT, 4);
            }
            return;
        }

        int glassPaneOfferIdx = -1;
        for (int i = 0; i < offers.size(); i++) {
            TradeOffer offer = offers.get(i);
            if (offer.getDisplayedFirstBuyItem().isOf(Items.GLASS_PANE) && offer.getSellItem().isOf(Items.EMERALD)) {
                glassPaneOfferIdx = i;
                break;
            }
        }

        if (glassPaneOfferIdx == -1) {
            sendChat(client, "[AutoGlass] Glass Pane -> Emerald trade not found on this Villager!", Formatting.RED);
            stop(client, false);
            return;
        }

        TradeOffer offer = offers.get(glassPaneOfferIdx);
        if (offer.isDisabled()) {
            player.closeHandledScreen();
            villagerRestockWaitTicks = 60;
            transition(State.DECIDE_NEXT, 3);
            return;
        }

        int cost = offer.getDisplayedFirstBuyItem().getCount();
        int panes = countInventoryItem(player, Items.GLASS_PANE);
        int empty = countEmptySlots(player);

        if (panes < cost || empty == 0) {
            player.closeHandledScreen();
            transition(State.DECIDE_NEXT, 2);
            return;
        }

        // Same instant autofill as Shift+Space in the Villager trade screen (loads full stack of Glass Panes)
        selectedTradeIndex = glassPaneOfferIdx;
        handler.setRecipeIndex(selectedTradeIndex);
        handler.switchTo(selectedTradeIndex);
        if (client.getNetworkHandler() != null) {
            client.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(selectedTradeIndex));
        }

        transition(State.VILLAGER_TAKE_OUTPUT, FAST_TRADE_DELAY_TICKS);
    }

    private void handleVillagerTakeOutput(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof MerchantScreenHandler handler)) {
            transition(State.DECIDE_NEXT, 2);
            return;
        }

        // Shift + Left Click on output slot (slot 2) to instantly collect all Emeralds for that stack
        click(client, handler, 2, 0, SlotActionType.QUICK_MOVE);

        // Immediately loop back to autofill the next stack (Space -> Shift+Left-Click rapid cycle)
        transition(State.VILLAGER_SELECT_TRADE, FAST_TRADE_DELAY_TICKS);
    }

    // ==================== CHEST DEPOSIT ====================

    private void handleOpenChest(MinecraftClient client, ClientPlayerEntity player) {
        BlockPos chestPos = findNearbyBlock(client, player, Blocks.CHEST, 4, true);
        if (chestPos == null) {
            sendChat(client, "[AutoGlass] Chest not found nearby! Place a Chest on your left.", Formatting.RED);
            stop(client, false);
            return;
        }
        lookAt(player, Vec3d.ofCenter(chestPos));
        BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(chestPos), Direction.EAST, chestPos, false);
        client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
        transition(State.WAIT_CHEST_SCREEN, 4);
    }

    private void handleDepositChest(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            transition(State.OPEN_CHEST, 4);
            return;
        }

        int containerSize = handler.getRows() * 9;

        boolean hasRoom = false;
        for (int i = 0; i < containerSize; i++) {
            ItemStack st = handler.getSlot(i).getStack();
            if (st.isEmpty() || (st.isOf(Items.EMERALD_BLOCK) && st.getCount() < st.getMaxCount())) {
                hasRoom = true;
                break;
            }
        }

        if (!hasRoom) {
            sendChat(client, "[AutoGlass] Chest is full! Stopping.", Formatting.YELLOW);
            stop(client, false);
            return;
        }

        for (int i = containerSize; i < containerSize + 36; i++) {
            if (handler.getSlot(i).getStack().isOf(Items.EMERALD_BLOCK)) {
                click(client, handler, i, 0, SlotActionType.QUICK_MOVE);
                cooldownTicks = FAST_CRAFT_DELAY_TICKS;
                return;
            }
        }

        player.closeHandledScreen();
        transition(State.FACE_VILLAGER_AFTER_CHEST, 3);
    }

    // ==================== HELPERS ====================

    private void transition(State nextState, int delayTicks) {
        this.state = nextState;
        this.cooldownTicks = delayTicks;
        this.stateTicks = 0;
    }

    private void sendShopCommand(MinecraftClient client) {
        if (client.getNetworkHandler() != null) {
            client.getNetworkHandler().sendChatCommand("shop");
        }
    }

    private void click(MinecraftClient client, ScreenHandler handler, int slotId, int button, SlotActionType action) {
        if (client.interactionManager != null && client.player != null) {
            client.interactionManager.clickSlot(handler.syncId, slotId, button, action, client.player);
        }
    }

    private void lookAt(ClientPlayerEntity player, Vec3d target) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double horizDist = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horizDist)));
        player.setYaw(MathHelper.wrapDegrees(yaw));
        player.setPitch(MathHelper.clamp(pitch, -90.0f, 90.0f));
    }

    private GenericContainerScreenHandler getContainerWithTitle(MinecraftClient client, String titleContains) {
        Screen screen = client.currentScreen;
        if (screen instanceof GenericContainerScreen containerScreen) {
            String title = screen.getTitle().getString().toLowerCase();
            if (title.contains(titleContains.toLowerCase())) {
                return containerScreen.getScreenHandler();
            }
        }
        return null;
    }

    private int findContainerSlotByItem(GenericContainerScreenHandler handler, Item item, int fallbackSlot) {
        int containerSize = handler.getRows() * 9;
        for (int i = 0; i < containerSize; i++) {
            if (handler.getSlot(i).getStack().isOf(item)) {
                return i;
            }
        }
        return fallbackSlot >= 0 ? Math.min(fallbackSlot, containerSize - 1) : -1;
    }

    private int findContainerSlotByNameOrItem(GenericContainerScreenHandler handler, String nameContains, Item fallbackItem, int fallbackSlot) {
        int containerSize = handler.getRows() * 9;
        for (int i = 0; i < containerSize; i++) {
            ItemStack st = handler.getSlot(i).getStack();
            if (!st.isEmpty() && st.getName().getString().toLowerCase().contains(nameContains.toLowerCase())) {
                return i;
            }
        }
        return findContainerSlotByItem(handler, fallbackItem, fallbackSlot);
    }

    private int findPlus32Slot(GenericContainerScreenHandler handler, int fallbackSlot) {
        int containerSize = handler.getRows() * 9;
        for (int i = 0; i < containerSize; i++) {
            ItemStack st = handler.getSlot(i).getStack();
            if (!st.isEmpty() && st.getCount() == 32 && st.getName().getString().contains("+32")) {
                return i;
            }
        }
        for (int i = 0; i < containerSize; i++) {
            ItemStack st = handler.getSlot(i).getStack();
            if (st.isOf(Items.LIGHT_BLUE_STAINED_GLASS_PANE) && st.getCount() == 32) {
                return i;
            }
        }
        return Math.min(fallbackSlot, containerSize - 1);
    }

    private VillagerEntity findNearbyVillager(MinecraftClient client, ClientPlayerEntity player, double radius) {
        List<VillagerEntity> villagers = client.world.getEntitiesByClass(
                VillagerEntity.class,
                player.getBoundingBox().expand(radius),
                VillagerEntity::isAlive
        );
        return villagers.stream()
                .min(Comparator.comparingDouble(v -> v.squaredDistanceTo(player)))
                .orElse(null);
    }

    private BlockPos findNearbyBlock(MinecraftClient client, ClientPlayerEntity player, net.minecraft.block.Block block, int radius, boolean preferLowerY) {
        BlockPos origin = player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -2; dy <= 3; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    if (client.world.getBlockState(pos).isOf(block)) {
                        double distSq = pos.getSquaredDistance(origin);
                        double score = preferLowerY ? (distSq + Math.max(0, dy) * 10.0) : distSq;
                        if (score < bestScore) {
                            bestScore = score;
                            best = pos;
                        }
                    }
                }
            }
        }
        return best;
    }

    private int countInventoryItem(ClientPlayerEntity player, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getStack(i);
            if (st.isOf(item)) {
                total += st.getCount();
            }
        }
        return total;
    }

    private int countEmptySlots(ClientPlayerEntity player) {
        int empty = 0;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getStack(i).isEmpty()) {
                empty++;
            }
        }
        return empty;
    }

    private int countCraftingInvItem(CraftingScreenHandler handler, Item item) {
        int total = 0;
        for (int i = 10; i <= 45; i++) {
            ItemStack st = handler.getSlot(i).getStack();
            if (st.isOf(item)) {
                total += st.getCount();
            }
        }
        return total;
    }

    private int countEmptyCraftingInvSlots(CraftingScreenHandler handler) {
        int empty = 0;
        for (int i = 10; i <= 45; i++) {
            if (handler.getSlot(i).getStack().isEmpty()) {
                empty++;
            }
        }
        return empty;
    }

    private int findEmptyCraftingInvSlot(CraftingScreenHandler handler) {
        for (int i = 10; i <= 45; i++) {
            if (handler.getSlot(i).getStack().isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    private int findLargestCraftingInvSlot(CraftingScreenHandler handler, Item item, int minCount) {
        int bestSlot = -1;
        int bestCount = minCount - 1;
        for (int i = 10; i <= 45; i++) {
            ItemStack st = handler.getSlot(i).getStack();
            if (st.isOf(item) && st.getCount() > bestCount) {
                bestCount = st.getCount();
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    private void sendChat(MinecraftClient client, String msg, Formatting color) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal(msg).formatted(color), false);
        }
    }
}
