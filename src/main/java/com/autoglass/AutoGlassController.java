package com.autoglass;

import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.SelectMerchantTradeC2SPacket;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.Hand;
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

        // Crafting Table: Glass -> Glass Panes OR Emeralds -> Emerald Blocks
        CLOSE_BEFORE_CRAFT,
        OPEN_CRAFTING_TABLE,
        WAIT_CRAFTING_SCREEN,
        CRAFT_STEP,

        // Villager Trade: Glass Pane -> Emerald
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

    // Safe human-like delay between GUI clicks (4 ticks = 0.2s)
    private static final int CLICK_DELAY_TICKS = 4;
    private static final int WAIT_TIMEOUT_TICKS = 60;

    // Target Glass to buy per restock (192 = 3 stacks -> crafts 512 Glass Panes = 8 stacks, leaving plenty of room)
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

    private final Deque<QueuedClick> craftQueue = new ArrayDeque<>();

    public boolean isRunning() {
        return running;
    }

    public void start(MinecraftClient client) {
        running = true;
        state = State.DECIDE_NEXT;
        cooldownTicks = 2;
        stateTicks = 0;
        villagerRestockWaitTicks = 0;
        selectedTradeIndex = -1;
        craftQueue.clear();
        sendChat(client, "[AutoGlass] ON - Loop started (Press Numpad 9 to stop).", Formatting.GREEN);
    }

    public void stop(MinecraftClient client, boolean notify) {
        running = false;
        state = State.IDLE;
        cooldownTicks = 0;
        stateTicks = 0;
        villagerRestockWaitTicks = 0;
        craftQueue.clear();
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
                transition(State.WAIT_SHOP_MENU, 8);
            }
            case WAIT_SHOP_MENU -> handleShopMenu(client);
            case WAIT_BLOCKS_MENU -> handleBlocksMenu(client);
            case WAIT_BUYING_GLASS -> handleBuyingGlass(client, player);

            // ---- CRAFTING TABLE ----
            case CLOSE_BEFORE_CRAFT -> {
                if (client.currentScreen != null) {
                    player.closeHandledScreen();
                }
                transition(State.OPEN_CRAFTING_TABLE, 5);
            }
            case OPEN_CRAFTING_TABLE -> handleOpenCraftingTable(client, player);
            case WAIT_CRAFTING_SCREEN -> {
                if (client.currentScreen instanceof CraftingScreen && player.currentScreenHandler instanceof CraftingScreenHandler) {
                    craftQueue.clear();
                    transition(State.CRAFT_STEP, 3);
                } else if (stateTicks > WAIT_TIMEOUT_TICKS) {
                    transition(State.OPEN_CRAFTING_TABLE, 5);
                }
            }
            case CRAFT_STEP -> handleCraftStep(client, player);

            // ---- VILLAGER ----
            case CLOSE_BEFORE_VILLAGER -> {
                if (client.currentScreen != null) {
                    player.closeHandledScreen();
                }
                transition(State.OPEN_VILLAGER, 5);
            }
            case OPEN_VILLAGER -> handleOpenVillager(client, player);
            case WAIT_VILLAGER_SCREEN -> {
                if (client.currentScreen instanceof MerchantScreen && player.currentScreenHandler instanceof MerchantScreenHandler) {
                    transition(State.VILLAGER_SELECT_TRADE, 4);
                } else if (stateTicks > WAIT_TIMEOUT_TICKS) {
                    transition(State.DECIDE_NEXT, 5);
                }
            }
            case VILLAGER_SELECT_TRADE -> handleVillagerSelectTrade(client, player);
            case VILLAGER_TAKE_OUTPUT -> handleVillagerTakeOutput(client, player);

            // ---- CHEST ----
            case CLOSE_BEFORE_CHEST -> {
                if (client.currentScreen != null) {
                    player.closeHandledScreen();
                }
                transition(State.OPEN_CHEST, 5);
            }
            case OPEN_CHEST -> handleOpenChest(client, player);
            case WAIT_CHEST_SCREEN -> {
                if (client.currentScreen instanceof GenericContainerScreen && player.currentScreenHandler instanceof GenericContainerScreenHandler) {
                    transition(State.DEPOSIT_CHEST_STEP, 4);
                } else if (stateTicks > WAIT_TIMEOUT_TICKS) {
                    transition(State.OPEN_CHEST, 5);
                }
            }
            case DEPOSIT_CHEST_STEP -> handleDepositChest(client, player);
            case FACE_VILLAGER_AFTER_CHEST -> {
                VillagerEntity villager = findNearbyVillager(client, player, 5.0);
                if (villager != null) {
                    lookAt(player, villager.getEyePos());
                }
                transition(State.DECIDE_NEXT, 4);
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

        // 1. If we already crafted Emerald Blocks, deposit them in the left chest first
        if (emeraldBlocks > 0 && (emeralds < 9 || empty <= 2)) {
            transition(State.CLOSE_BEFORE_CHEST, 2);
            return;
        }

        // 2. If we have 3+ stacks of Emeralds (or inventory is getting full with emeralds), craft Emerald Blocks
        if (emeralds >= EMERALD_COMPRESS_THRESHOLD || (emeralds >= 9 && empty <= 3)) {
            craftMode = CraftMode.EMERALD_BLOCKS;
            transition(State.CLOSE_BEFORE_CRAFT, 2);
            return;
        }

        // 3. If we have Glass Panes and the villager is ready, trade them for Emeralds
        if (panes >= 16 && villagerRestockWaitTicks == 0) {
            transition(State.CLOSE_BEFORE_VILLAGER, 2);
            return;
        }

        // 4. If we have Glass and free space, craft Glass Panes
        if (glass >= 6 && empty >= 3) {
            craftMode = CraftMode.GLASS_PANES;
            transition(State.CLOSE_BEFORE_CRAFT, 2);
            return;
        }

        // 5. If we need Glass and have free space, buy Glass from /shop
        if (glass < 6 && panes < 16 && empty >= 4) {
            transition(State.OPEN_SHOP, 2);
            return;
        }

        // 6. If waiting on villager restock, deposit any leftover emerald blocks or wait gently
        if (villagerRestockWaitTicks > 0) {
            if (emeralds >= 9) {
                craftMode = CraftMode.EMERALD_BLOCKS;
                transition(State.CLOSE_BEFORE_CRAFT, 2);
                return;
            }
            if (emeraldBlocks > 0) {
                transition(State.CLOSE_BEFORE_CHEST, 2);
                return;
            }
            cooldownTicks = 10;
            return;
        }

        // Fallback: try trading remaining panes if any (>= 1)
        if (panes > 0) {
            transition(State.CLOSE_BEFORE_VILLAGER, 2);
            return;
        }

        cooldownTicks = 10;
    }

    // ==================== SHOP BUYING ====================

    private void handleShopMenu(MinecraftClient client) {
        GenericContainerScreenHandler handler = getContainerWithTitle(client, "shop menu");
        if (handler == null) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.OPEN_SHOP, 5);
            }
            return;
        }
        // Blocks category = Oak Log (slot 16)
        int blocksSlot = findContainerSlotByNameOrItem(handler, "blocks", Items.OAK_LOG, 16);
        click(client, handler, blocksSlot, 0, SlotActionType.PICKUP);
        transition(State.WAIT_BLOCKS_MENU, CLICK_DELAY_TICKS + 2);
    }

    private void handleBlocksMenu(MinecraftClient client) {
        // Note: on this server the Blocks page title shows "Could not get displayname."
        // So we detect it by checking for a GenericContainerScreen containing Glass (slot 21) and NOT "shop menu"/"buying"
        if (!(client.currentScreen instanceof GenericContainerScreen containerScreen)) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.OPEN_SHOP, 5);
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
                transition(State.OPEN_SHOP, 5);
            }
            return;
        }

        click(client, handler, glassSlot, 0, SlotActionType.PICKUP);
        transition(State.WAIT_BUYING_GLASS, CLICK_DELAY_TICKS + 2);
    }

    private void handleBuyingGlass(MinecraftClient client, ClientPlayerEntity player) {
        GenericContainerScreenHandler handler = getContainerWithTitle(client, "buying");
        if (handler == null) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                transition(State.DECIDE_NEXT, 5);
            }
            return;
        }

        int currentGlassInInv = countInventoryItem(player, Items.GLASS);
        int empty = countEmptySlots(player);

        // Stop buying once we have ~3 stacks of Glass (or inventory is filling up)
        if (currentGlassInInv >= TARGET_GLASS_STOCK || empty <= 10) {
            player.closeHandledScreen();
            craftMode = CraftMode.GLASS_PANES;
            transition(State.OPEN_CRAFTING_TABLE, 5);
            return;
        }

        // Check selected quantity in center Glass slot (slot 22)
        int centerGlassSlot = findContainerSlotByItem(handler, Items.GLASS, 22);
        int selectedQty = handler.getSlot(centerGlassSlot).getStack().getCount();

        if (selectedQty < 32) {
            // Click "+32" Light Blue Stained Glass Pane (slot 25) to bump quantity from 1 -> 33
            int plus32Slot = findPlus32Slot(handler, 25);
            click(client, handler, plus32Slot, 0, SlotActionType.PICKUP);
            cooldownTicks = CLICK_DELAY_TICKS + 1;
            return;
        }

        // Click Paper ("Click to purchase", slot 13) to buy 33 Glass
        int purchaseSlot = findContainerSlotByItem(handler, Items.PAPER, 13);
        click(client, handler, purchaseSlot, 0, SlotActionType.PICKUP);
        cooldownTicks = CLICK_DELAY_TICKS + 2;
        stateTicks = 0;
    }

    // ==================== CRAFTING TABLE ====================

    private void handleOpenCraftingTable(MinecraftClient client, ClientPlayerEntity player) {
        BlockPos found = findNearbyBlock(client, player, Blocks.CRAFTING_TABLE, 4, false);
        if (found != null) {
            lookAt(player, Vec3d.ofCenter(found));
            BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(found), Direction.UP, found, false);
            client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
            transition(State.WAIT_CRAFTING_SCREEN, 6);
        } else {
            sendChat(client, "[AutoGlass] Crafting Table not found nearby! Stopping.", Formatting.RED);
            stop(client, false);
        }
    }

    private void handleCraftStep(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof CraftingScreenHandler handler)) {
            transition(State.OPEN_CRAFTING_TABLE, 5);
            return;
        }

        if (!craftQueue.isEmpty()) {
            QueuedClick next = craftQueue.poll();
            click(client, handler, next.slotId, next.button, next.actionType);
            cooldownTicks = CLICK_DELAY_TICKS;
            return;
        }

        // Return cursor stack if holding anything
        if (!handler.getCursorStack().isEmpty()) {
            int emptySlot = findEmptyCraftingInvSlot(handler);
            if (emptySlot != -1) {
                click(client, handler, emptySlot, 0, SlotActionType.PICKUP);
                cooldownTicks = CLICK_DELAY_TICKS;
                return;
            }
        }

        // Clear any leftover items from 3x3 crafting grid (slots 1..9)
        for (int i = 1; i <= 9; i++) {
            if (!handler.getSlot(i).getStack().isEmpty()) {
                click(client, handler, i, 0, SlotActionType.QUICK_MOVE);
                cooldownTicks = CLICK_DELAY_TICKS;
                return;
            }
        }

        if (craftMode == CraftMode.GLASS_PANES) {
            int glass = countCraftingInvItem(handler, Items.GLASS);
            int empty = countEmptyCraftingInvSlots(handler);

            if (glass < 6 || empty <= 2) {
                transition(State.CLOSE_BEFORE_VILLAGER, 3);
                return;
            }

            if (queueGlassPanesRecipe(handler)) {
                craftQueue.add(new QueuedClick(0, 0, SlotActionType.QUICK_MOVE));
                cooldownTicks = 1;
                return;
            }
            transition(State.CLOSE_BEFORE_VILLAGER, 3);
        } else {
            // EMERALD_BLOCKS mode
            int emeralds = countCraftingInvItem(handler, Items.EMERALD);
            if (emeralds < 9) {
                transition(State.CLOSE_BEFORE_CHEST, 3);
                return;
            }

            if (queueEmeraldBlocksRecipe(handler)) {
                craftQueue.add(new QueuedClick(0, 0, SlotActionType.QUICK_MOVE));
                cooldownTicks = 1;
                return;
            }
            transition(State.CLOSE_BEFORE_CHEST, 3);
        }
    }

    /**
     * Places Glass into slots 1, 2, 3, 4, 5, 6 (2x3 Glass Pane recipe) using fast split.
     */
    private boolean queueGlassPanesRecipe(CraftingScreenHandler handler) {
        int invSlot = findLargestCraftingInvSlot(handler, Items.GLASS, 6);
        if (invSlot == -1) return false;

        int count = handler.getSlot(invSlot).getStack().getCount();
        if (count >= 12) {
            // Fast split across 6 slots (e.g., 64 -> 8,16,8, 8,16,8 -> crafts 128 Glass Panes at once!)
            craftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(1, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(1, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(4, 0, SlotActionType.PICKUP));

            craftQueue.add(new QueuedClick(1, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(2, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(1, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(3, 0, SlotActionType.PICKUP));

            craftQueue.add(new QueuedClick(4, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(5, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(4, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(6, 0, SlotActionType.PICKUP));
        } else {
            // Small stack (6..11): place 1 in each of slots 1..6
            craftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
            for (int s = 1; s <= 6; s++) {
                craftQueue.add(new QueuedClick(s, 1, SlotActionType.PICKUP));
            }
            if (count > 6) {
                craftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
            }
        }
        return true;
    }

    /**
     * Places Emeralds into all 9 slots (1..9) for Emerald Blocks using fast split.
     */
    private boolean queueEmeraldBlocksRecipe(CraftingScreenHandler handler) {
        int invSlot = findLargestCraftingInvSlot(handler, Items.EMERALD, 9);
        if (invSlot == -1) return false;

        int count = handler.getSlot(invSlot).getStack().getCount();
        if (count >= 18) {
            // Fast split across 9 slots (64 -> min 4 per slot -> crafts 4 Emerald Blocks per batch)
            craftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(1, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(1, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(4, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(1, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(7, 0, SlotActionType.PICKUP));

            craftQueue.add(new QueuedClick(1, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(2, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(1, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(3, 0, SlotActionType.PICKUP));

            craftQueue.add(new QueuedClick(4, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(5, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(4, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(6, 0, SlotActionType.PICKUP));

            craftQueue.add(new QueuedClick(7, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(8, 0, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(7, 1, SlotActionType.PICKUP));
            craftQueue.add(new QueuedClick(9, 0, SlotActionType.PICKUP));
        } else {
            // Small stack (9..17): place 1 in each of slots 1..9
            craftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
            for (int s = 1; s <= 9; s++) {
                craftQueue.add(new QueuedClick(s, 1, SlotActionType.PICKUP));
            }
            if (count > 9) {
                craftQueue.add(new QueuedClick(invSlot, 0, SlotActionType.PICKUP));
            }
        }
        return true;
    }

    // ==================== VILLAGER TRADING ====================

    private void handleOpenVillager(MinecraftClient client, ClientPlayerEntity player) {
        VillagerEntity villager = findNearbyVillager(client, player, 5.0);
        if (villager == null) {
            sendChat(client, "[AutoGlass] Villager not found in front of you! Stopping.", Formatting.RED);
            stop(client, false);
            return;
        }
        lookAt(player, villager.getEyePos());
        client.interactionManager.interactEntity(player, villager, Hand.MAIN_HAND);
        transition(State.WAIT_VILLAGER_SCREEN, 6);
    }

    private void handleVillagerSelectTrade(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof MerchantScreenHandler handler)) {
            transition(State.DECIDE_NEXT, 4);
            return;
        }

        TradeOfferList offers = handler.getRecipes();
        if (offers.isEmpty()) {
            if (stateTicks > WAIT_TIMEOUT_TICKS) {
                player.closeHandledScreen();
                transition(State.DECIDE_NEXT, 5);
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
            // Villager out of stock -> close and wait 3 seconds for restock
            player.closeHandledScreen();
            villagerRestockWaitTicks = 60;
            transition(State.DECIDE_NEXT, 5);
            return;
        }

        int cost = offer.getDisplayedFirstBuyItem().getCount();
        int panes = countInventoryItem(player, Items.GLASS_PANE);
        int empty = countEmptySlots(player);

        if (panes < cost || empty == 0) {
            player.closeHandledScreen();
            transition(State.DECIDE_NEXT, 4);
            return;
        }

        selectedTradeIndex = glassPaneOfferIdx;
        handler.setRecipeIndex(selectedTradeIndex);
        handler.switchTo(selectedTradeIndex);
        if (client.getNetworkHandler() != null) {
            client.getNetworkHandler().sendPacket(new SelectMerchantTradeC2SPacket(selectedTradeIndex));
        }

        transition(State.VILLAGER_TAKE_OUTPUT, CLICK_DELAY_TICKS);
    }

    private void handleVillagerTakeOutput(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof MerchantScreenHandler handler)) {
            transition(State.DECIDE_NEXT, 4);
            return;
        }

        // Shift + Left Click output slot (slot 2) to trade as many Glass Panes as possible
        click(client, handler, 2, 0, SlotActionType.QUICK_MOVE);

        // Re-check if we can trade again or need to move on
        transition(State.VILLAGER_SELECT_TRADE, CLICK_DELAY_TICKS + 1);
    }

    // ==================== CHEST DEPOSIT ====================

    private void handleOpenChest(MinecraftClient client, ClientPlayerEntity player) {
        // Prefer the lower/closest single chest next to the Crafting Table (on the left)
        BlockPos chestPos = findNearbyBlock(client, player, Blocks.CHEST, 4, true);
        if (chestPos == null) {
            sendChat(client, "[AutoGlass] Chest not found nearby! Place a Chest on your left.", Formatting.RED);
            stop(client, false);
            return;
        }
        lookAt(player, Vec3d.ofCenter(chestPos));
        BlockHitResult hit = new BlockHitResult(Vec3d.ofCenter(chestPos), Direction.EAST, chestPos, false);
        client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
        transition(State.WAIT_CHEST_SCREEN, 6);
    }

    private void handleDepositChest(MinecraftClient client, ClientPlayerEntity player) {
        if (!(player.currentScreenHandler instanceof GenericContainerScreenHandler handler)) {
            transition(State.OPEN_CHEST, 5);
            return;
        }

        int containerSize = handler.getRows() * 9;

        // Check if chest has room for Emerald Blocks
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

        // Shift + Left Click every Emerald Block stack from player inventory into the Chest
        for (int i = containerSize; i < containerSize + 36; i++) {
            if (handler.getSlot(i).getStack().isOf(Items.EMERALD_BLOCK)) {
                click(client, handler, i, 0, SlotActionType.QUICK_MOVE);
                cooldownTicks = CLICK_DELAY_TICKS;
                return;
            }
        }

        // All Emerald Blocks deposited! Close chest and look back at Villager
        player.closeHandledScreen();
        transition(State.FACE_VILLAGER_AFTER_CHEST, 5);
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
                        // When two chests are stacked (like in the screenshot), prefer the lower chest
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
