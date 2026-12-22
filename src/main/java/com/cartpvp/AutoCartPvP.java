package com.cartpvp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.BlockItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;

public class AutoCartPvP implements ClientModInitializer {

    /** Semua delay dalam tick (20 tick = 1 detik). */
    static class Config {
        int holdTicks = 10;      // lama narik busur: 0,5 detik
        int railDelay = 1;       // jeda setelah panah lepas
        int cartDelay = 1;       // jeda setelah rail
        boolean returnToBow = true;
        int returnDelay = 4;     // jeda sebelum balik ke busur
    }

    private enum Step { IDLE, RAIL, CART, RETURN }

    private Config config = new Config();
    private KeyBinding toggleKey;
    private boolean enabled = false;

    private Step step = Step.IDLE;
    private int wait = 0;
    private int bowSlot = 0;
    private BlockHitResult target;
    private BlockPos railPos;

    @Override
    public void onInitializeClient() {
        loadConfig();
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autocartpvp.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_V, "category.autocartpvp"));
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
    }

    private void tick(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null || client.world == null) {
            step = Step.IDLE;
            return;
        }

        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            step = Step.IDLE;
            message(player, "Mode CART PvP: " + (enabled ? "AKTIF" : "MATI"));
        }

        if (!enabled) return;
        if (client.currentScreen != null) {
            step = Step.IDLE;
            return;
        }

        if (step == Step.IDLE) {
            autoRelease(client, player);
            return;
        }

        if (wait > 0) {
            wait--;
            return;
        }

        switch (step) {
            case RAIL -> placeRail(client, player);
            case CART -> placeCart(client, player);
            case RETURN -> {
                player.getInventory().selectedSlot = bowSlot;
                step = Step.IDLE;
            }
            default -> step = Step.IDLE;
        }
    }

    private void autoRelease(MinecraftClient client, ClientPlayerEntity player) {
        if (!player.isUsingItem() || player.getActiveHand() != Hand.MAIN_HAND) return;
        if (!player.getActiveItem().isOf(Items.BOW)) return;
        if (player.getItemUseTime() < config.holdTicks) return;
        // Kalau rail/cart tidak ada di hotbar, busur dibiarkan normal
        if (findSlot(player, AutoCartPvP::isRail) < 0 || findSlot(player, s -> s.isOf(Items.TNT_MINECART)) < 0) return;

        // Harus membidik sisi atas blok dalam jangkauan
        if (!(client.crosshairTarget instanceof BlockHitResult hit)
                || hit.getType() != HitResult.Type.BLOCK
                || hit.getSide() != Direction.UP) return;

        target = hit;
        bowSlot = player.getInventory().selectedSlot;
        client.options.useKey.setPressed(false);
        client.interactionManager.stopUsingItem(player);
        step = Step.RAIL;
        wait = config.railDelay - 1;
    }

    private void placeRail(MinecraftClient client, ClientPlayerEntity player) {
        int slot = findSlot(player, AutoCartPvP::isRail);
        if (slot < 0) { step = Step.IDLE; return; }
        player.getInventory().selectedSlot = slot;

        BlockPos clicked = target.getBlockPos();
        // Rumput/salju tipis akan diganti, selain itu rail ada di atas blok
        boolean replace = client.world.getBlockState(clicked).isReplaceable();
        railPos = replace ? clicked : clicked.up();

        ActionResult result = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, target);
        if (!result.isAccepted()) { step = Step.IDLE; return; }
        player.swingHand(Hand.MAIN_HAND);
        step = Step.CART;
        wait = config.cartDelay - 1;
    }

    private void placeCart(MinecraftClient client, ClientPlayerEntity player) {
        int slot = findSlot(player, s -> s.isOf(Items.TNT_MINECART));
        if (slot < 0 || !(client.world.getBlockState(railPos).getBlock() instanceof AbstractRailBlock)) {
            step = Step.IDLE;
            return;
        }
        player.getInventory().selectedSlot = slot;

        BlockHitResult onRail = new BlockHitResult(Vec3d.ofCenter(railPos), Direction.UP, railPos, false);
        if (client.interactionManager.interactBlock(player, Hand.MAIN_HAND, onRail).isAccepted()) {
            player.swingHand(Hand.MAIN_HAND);
        }
        step = config.returnToBow ? Step.RETURN : Step.IDLE;
        wait = config.returnDelay - 1;
    }

    private static boolean isRail(ItemStack stack) {
        return stack.getItem() instanceof BlockItem item && item.getBlock() instanceof AbstractRailBlock;
    }

    private static int findSlot(ClientPlayerEntity player, Predicate<ItemStack> match) {
        for (int i = 0; i < 9; i++) {
            if (match.test(player.getInventory().getStack(i))) return i;
        }
        return -1;
    }

    private static void message(ClientPlayerEntity player, String text) {
        player.sendMessage(Text.literal(text), true);
    }

    private void loadConfig() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("autocartpvp.json");
        Gson gson = new GsonBuilder().setPrettyPrinting().create();
        try {
            if (Files.exists(path)) {
                Config loaded = gson.fromJson(Files.readString(path), Config.class);
                if (loaded != null) config = loaded;
            } else {
                Files.writeString(path, gson.toJson(config));
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("[AutoCartPvP] Config gagal dibaca, pakai default: " + e.getMessage());
        }
    }
}
