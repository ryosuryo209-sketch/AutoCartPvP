package com.cartpvp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.AbstractFireBlock;
import net.minecraft.block.AbstractRailBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.item.BlockItem;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;

public class AutoCartPvP implements ClientModInitializer {

    private enum Mode { BOW, CROSSBOW }

    /** Semua waktu dalam tick (20 tick = 1 detik). */
    static class Config {
        String mode = "BOW";
        int bowDrawTicks = 6;   // narik busur 0,3 detik
        int lookMs = 220;       // lama kamera berputar (milidetik)
        int stepDelay = 1;      // jeda antar aksi
    }

    private enum Step { IDLE, BOW_RAIL, BOW_CART, XBOW_WAIT_RAIL, XBOW_CART, XBOW_FIRE, XBOW_AIM }

    private final Gson gson = new GsonBuilder().setPrettyPrinting().create();
    private Config config = new Config();
    private Mode mode = Mode.BOW;
    private KeyBinding toggleKey;
    private KeyBinding modeKey;
    private boolean enabled = false;

    private Step step = Step.IDLE;
    private int wait = 0;
    private int timeout = 0;
    private BlockPos railPos;
    private BlockPos firePos;
    private BlockHitResult ground;   // blok tempat rail (mode bow)

    private boolean looking = false;
    private long lookStart;
    private float fromYaw, fromPitch, turnYaw, turnPitch;

    @Override
    public void onInitializeClient() {
        loadConfig();
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autocartpvp.toggle", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_V, "category.autocartpvp"));
        modeKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.autocartpvp.mode", InputUtil.Type.KEYSYM, GLFW.GLFW_KEY_B, "category.autocartpvp"));
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        // Kamera digerakkan tiap frame (bukan tiap tick) supaya tidak patah-patah
        WorldRenderEvents.END.register(context -> turnCamera(MinecraftClient.getInstance().player));

        // Mode crossbow: mulai saat kamu sendiri memasang rail
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world.isClient && enabled && mode == Mode.CROSSBOW && step == Step.IDLE
                    && hand == Hand.MAIN_HAND && isRail(player.getStackInHand(hand))) {
                BlockPos clicked = hit.getBlockPos();
                railPos = world.getBlockState(clicked).isReplaceable() ? clicked : clicked.offset(hit.getSide());
                step = Step.XBOW_WAIT_RAIL;
                wait = config.stepDelay;
                timeout = 10;
            }
            return ActionResult.PASS;
        });
    }

    private void tick(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null || client.world == null) {
            reset();
            return;
        }

        while (toggleKey.wasPressed()) {
            enabled = !enabled;
            reset();
            message(player, "Mode CART PvP: " + (enabled ? "AKTIF (" + mode + ")" : "MATI"));
        }
        while (modeKey.wasPressed()) {
            mode = mode == Mode.BOW ? Mode.CROSSBOW : Mode.BOW;
            config.mode = mode.name();
            saveConfig();
            reset();
            message(player, "Mode: " + mode + (enabled ? "" : " (mod masih MATI)"));
        }

        if (!enabled) return;
        if (client.currentScreen != null) {
            reset();
            return;
        }

        if (step == Step.IDLE) {
            if (mode == Mode.BOW) releaseBow(client, player);
            return;
        }
        if (looking) return;                // tunggu kamera selesai berputar
        if (wait > 0) {
            wait--;
            return;
        }

        switch (step) {
            case BOW_RAIL -> bowRail(client, player);
            case BOW_CART -> {
                placeCart(client, player);
                step = Step.IDLE;
            }
            case XBOW_WAIT_RAIL -> xbowStart(client, player);
            case XBOW_CART -> xbowCart(client, player);
            case XBOW_FIRE -> xbowFire(client, player);
            case XBOW_AIM -> {
                lookAt(Vec3d.ofBottomCenter(railPos).add(0, 0.35, 0));
                step = Step.IDLE;
            }
            default -> step = Step.IDLE;
        }
    }

    // ---------- MODE BOW ----------

    private void releaseBow(MinecraftClient client, ClientPlayerEntity player) {
        if (!player.isUsingItem() || player.getActiveHand() != Hand.MAIN_HAND) return;
        if (!player.getActiveItem().isOf(Items.BOW)) return;
        int held = player.getItemUseTime();
        if (held < config.bowDrawTicks) return;
        if (findSlot(player, AutoCartPvP::isRail) < 0 || findSlot(player, s -> s.isOf(Items.TNT_MINECART)) < 0) {
            message(player, "CART: butuh rail dan TNT minecart di hotbar");
            return;
        }

        BlockHitResult landing = predictLanding(client, player, held);
        client.options.useKey.setPressed(false);
        client.interactionManager.stopUsingItem(player);

        if (landing == null || landing.getSide() != Direction.UP) {
            message(player, "CART: panah tidak jatuh di atas blok");
            return;
        }
        BlockPos clicked = landing.getBlockPos();
        railPos = client.world.getBlockState(clicked).isReplaceable() ? clicked : clicked.up();
        Vec3d point = Vec3d.ofBottomCenter(clicked).add(0, 1, 0);
        if (point.distanceTo(player.getEyePos()) > 4.5) {
            message(player, "CART: jatuhnya terlalu jauh, bidik lebih tinggi");
            return;
        }
        if (railPos.equals(player.getBlockPos())) {
            message(player, "CART: panah jatuh di kakimu, dibatalkan");
            return;
        }
        ground = new BlockHitResult(point, Direction.UP, clicked, false);
        lookAt(point);
        step = Step.BOW_RAIL;
        wait = 0;
    }

    /** Simulasi lintasan panah vanilla untuk mencari blok tempat jatuhnya. */
    private BlockHitResult predictLanding(MinecraftClient client, ClientPlayerEntity player, int held) {
        float pull = held / 20.0f;
        pull = Math.min((pull * pull + pull * 2.0f) / 3.0f, 1.0f);
        Vec3d velocity = player.getRotationVec(1.0f).multiply(pull * 3.0);
        Vec3d own = player.getVelocity();
        velocity = velocity.add(own.x, player.isOnGround() ? 0 : own.y, own.z);
        Vec3d pos = player.getEyePos().add(0, -0.1, 0);

        for (int i = 0; i < 100; i++) {
            Vec3d next = pos.add(velocity);
            BlockHitResult hit = client.world.raycast(new RaycastContext(pos, next,
                    RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
            if (hit.getType() == HitResult.Type.BLOCK) return hit;
            pos = next;
            velocity = velocity.multiply(0.99).add(0, -0.05, 0);
        }
        return null;
    }

    private void bowRail(MinecraftClient client, ClientPlayerEntity player) {
        if (!select(player, AutoCartPvP::isRail) || !use(client, player, ground)) {
            step = Step.IDLE;
            return;
        }
        step = Step.BOW_CART;
        wait = config.stepDelay;
    }

    // ---------- MODE CROSSBOW ----------

    private void xbowStart(MinecraftClient client, ClientPlayerEntity player) {
        if (!isRailAt(client, railPos)) {
            if (--timeout <= 0) step = Step.IDLE;
            return;
        }
        if (findSlot(player, s -> s.isOf(Items.TNT_MINECART)) < 0
                || findSlot(player, s -> s.isOf(Items.FLINT_AND_STEEL)) < 0
                || findSlot(player, AutoCartPvP::isLoadedCrossbow) < 0) {
            message(player, "CART: butuh TNT cart, flint and steel, crossbow terisi");
            step = Step.IDLE;
            return;
        }
        // Api dipasang satu blok di depan rail, di sisi kamu
        double dx = player.getX() - (railPos.getX() + 0.5);
        double dz = player.getZ() - (railPos.getZ() + 0.5);
        Direction toPlayer = Math.abs(dx) > Math.abs(dz)
                ? (dx > 0 ? Direction.EAST : Direction.WEST)
                : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
        firePos = railPos.offset(toPlayer);
        if (firePos.equals(player.getBlockPos())) {
            message(player, "CART: rail terlalu dekat, pasang minimal 2 blok di depan");
            step = Step.IDLE;
            return;
        }
        step = Step.XBOW_CART;
    }

    private void xbowCart(MinecraftClient client, ClientPlayerEntity player) {
        if (!placeCart(client, player)) {
            step = Step.IDLE;
            return;
        }
        lookAt(Vec3d.ofBottomCenter(firePos));
        step = Step.XBOW_FIRE;
        wait = config.stepDelay;
    }

    private void xbowFire(MinecraftClient client, ClientPlayerEntity player) {
        BlockPos below = firePos.down();
        if (!client.world.getBlockState(firePos).isReplaceable()
                || !client.world.getBlockState(below).isSideSolidFullSquare(client.world, below, Direction.UP)) {
            message(player, "CART: tidak bisa pasang api di depan rail");
            step = Step.IDLE;
            return;
        }
        BlockHitResult hit = new BlockHitResult(Vec3d.ofBottomCenter(firePos), Direction.UP, below, false);
        if (!select(player, s -> s.isOf(Items.FLINT_AND_STEEL)) || !use(client, player, hit)
                || !(client.world.getBlockState(firePos).getBlock() instanceof AbstractFireBlock)) {
            step = Step.IDLE;
            return;
        }
        select(player, AutoCartPvP::isLoadedCrossbow);
        step = Step.XBOW_AIM;
        wait = config.stepDelay;
    }

    // ---------- BANTUAN ----------

    private boolean placeCart(MinecraftClient client, ClientPlayerEntity player) {
        if (!isRailAt(client, railPos) || !select(player, s -> s.isOf(Items.TNT_MINECART))) return false;
        return use(client, player,
                new BlockHitResult(Vec3d.ofCenter(railPos), Direction.UP, railPos, false));
    }

    private boolean use(MinecraftClient client, ClientPlayerEntity player, BlockHitResult hit) {
        ActionResult result = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
        if (result.isAccepted()) player.swingHand(Hand.MAIN_HAND);
        return result.isAccepted();
    }

    private void lookAt(Vec3d point) {
        ClientPlayerEntity player = MinecraftClient.getInstance().player;
        if (player == null) return;
        Vec3d d = point.subtract(player.getEyePos());
        float yaw = (float) Math.toDegrees(Math.atan2(d.z, d.x)) - 90.0f;
        float pitch = (float) -Math.toDegrees(Math.atan2(d.y, Math.sqrt(d.x * d.x + d.z * d.z)));
        fromYaw = player.getYaw();
        fromPitch = player.getPitch();
        turnYaw = MathHelper.wrapDegrees(yaw - fromYaw);
        turnPitch = pitch - fromPitch;
        lookStart = System.nanoTime();
        looking = true;
    }

    private void turnCamera(ClientPlayerEntity player) {
        if (!looking || player == null) return;
        float t = (System.nanoTime() - lookStart) / (Math.max(1, config.lookMs) * 1_000_000.0f);
        t = Math.min(t, 1.0f);
        float eased = t * t * (3.0f - 2.0f * t);   // pelan - cepat - pelan
        player.setYaw(fromYaw + turnYaw * eased);
        player.setPitch(fromPitch + turnPitch * eased);
        if (t >= 1.0f) looking = false;
    }

    private void reset() {
        step = Step.IDLE;
        looking = false;
        wait = 0;
    }

    private static boolean isRailAt(MinecraftClient client, BlockPos pos) {
        return client.world.getBlockState(pos).getBlock() instanceof AbstractRailBlock;
    }

    private static boolean isRail(ItemStack stack) {
        return stack.getItem() instanceof BlockItem item && item.getBlock() instanceof AbstractRailBlock;
    }

    private static boolean isLoadedCrossbow(ItemStack stack) {
        return stack.isOf(Items.CROSSBOW) && CrossbowItem.isCharged(stack);
    }

    private static int findSlot(ClientPlayerEntity player, Predicate<ItemStack> match) {
        for (int i = 0; i < 9; i++) {
            if (match.test(player.getInventory().getStack(i))) return i;
        }
        return -1;
    }

    private static boolean select(ClientPlayerEntity player, Predicate<ItemStack> match) {
        int slot = findSlot(player, match);
        if (slot >= 0) player.getInventory().selectedSlot = slot;
        return slot >= 0;
    }

    private static void message(ClientPlayerEntity player, String text) {
        player.sendMessage(Text.literal(text), true);
    }

    private Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve("autocartpvp.json");
    }

    private void loadConfig() {
        try {
            if (Files.exists(configPath())) {
                Config loaded = gson.fromJson(Files.readString(configPath()), Config.class);
                if (loaded != null) config = loaded;
            }
            mode = "CROSSBOW".equals(config.mode) ? Mode.CROSSBOW : Mode.BOW;
        } catch (IOException | RuntimeException e) {
            System.err.println("[AutoCartPvP] Config gagal dibaca: " + e.getMessage());
        }
        saveConfig();
    }

    private void saveConfig() {
        try {
            Files.writeString(configPath(), gson.toJson(config));
        } catch (IOException e) {
            System.err.println("[AutoCartPvP] Config gagal disimpan: " + e.getMessage());
        }
    }
}
