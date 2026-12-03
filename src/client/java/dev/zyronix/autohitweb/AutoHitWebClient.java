package dev.zyronix.autohitweb;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.util.Mth;
import org.lwjgl.glfw.GLFW;

public final class AutoHitWebClient implements ClientModInitializer {
    private static final Path CONFIG = FabricLoader.getInstance()
            .getConfigDir().resolve("autohitweb.properties");

    private static KeyMapping menuKey;
    private static KeyMapping toggleAimKey;
    private static KeyMapping toggleWebKey;
    private static long lastWebAttempt;
    private static Player pendingTarget;
    private static int pendingTicks;
    private static Player attackCandidate;
    private static double candidateDamageBaseline;
    private static int candidateTicks;

    public static boolean autoAim = true;
    public static boolean autoWeb = true;
    public static double aimSpeed = 85.0;
    public static double targetRange = 4.0;
    public static int webDelayMs = 0;

    @Override
    public void onInitializeClient() {
        loadConfig();

        menuKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohitweb.open_menu", GLFW.GLFW_KEY_F4, KeyMapping.Category.MISC));
        toggleAimKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohitweb.toggle_aim", GLFW.GLFW_KEY_F6, KeyMapping.Category.MISC));
        toggleWebKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.autohitweb.toggle_web", GLFW.GLFW_KEY_F7, KeyMapping.Category.MISC));

        // This event is for an entity attack, not an arbitrary left-click.
        // PASS preserves vanilla attack handling.
        AttackEntityCallback.EVENT.register((attacker, level, hand, entity, hitResult) -> {
            Minecraft client = Minecraft.getInstance();
            if (level.isClientSide() && attacker == client.player
                    && entity instanceof Player target
                    && !attacker.isSpectator() && autoWeb
                    && hasCobwebInHotbar(attacker)) {
                clearPendingTarget();
                attackCandidate = target;
                candidateDamageBaseline = target.getHealth() + target.getAbsorptionAmount();
                candidateTicks = 0;
            }
            return InteractionResult.PASS;
        });

        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            while (menuKey.consumeClick()) {
                client.gui.setScreen(new AutoHitWebScreen());
            }
            while (toggleAimKey.consumeClick()) {
                autoAim = !autoAim;
                saveConfig();
            }
            while (toggleWebKey.consumeClick()) {
                autoWeb = !autoWeb;
                if (!autoWeb) clearPendingTarget();
                saveConfig();
            }

            if (client.player == null || client.level == null || client.gameMode == null) {
                clearPendingTarget();
                return;
            }
            if (client.gui.screen() != null) {
                clearPendingTarget();
                return;
            }
            if (!autoWeb) {
                clearPendingTarget();
                return;
            }

            // Never rotate or place unless a cobweb is currently available in the hotbar.
            if (!hasCobwebInHotbar(client.player)) {
                clearPendingTarget();
                return;
            }

            // Wait for the server-synchronized health/absorption change.
            // A mere click or rejected attack therefore does not start the web sequence.
            if (attackCandidate != null) {
                candidateTicks++;
                if (attackCandidate.isRemoved() || !attackCandidate.isAlive()
                        || candidateTicks > 12) {
                    clearAttackCandidate();
                } else {
                    double currentDamagePool = attackCandidate.getHealth()
                            + attackCandidate.getAbsorptionAmount();
                    if (currentDamagePool < candidateDamageBaseline - 0.01) {
                        pendingTarget = attackCandidate;
                        pendingTicks = 0;
                        clearAttackCandidate();
                    }
                }
            }

            if (pendingTarget == null) return;
            pendingTicks++;
            if (pendingTicks > 40 || pendingTarget.isRemoved() || !pendingTarget.isAlive()
                    || client.player.distanceToSqr(pendingTarget) > targetRange * targetRange) {
                clearPendingTarget();
                return;
            }

            if (autoAim) {
                aimAt(client.player, pendingTarget);
                if (isNearlyAimedAt(client.player, pendingTarget)) {
                    tryPlaceCobweb(client, pendingTarget);
                    clearPendingTarget();
                }
            } else {
                tryPlaceCobweb(client, pendingTarget);
                clearPendingTarget();
            }
        });
    }

    private static void clearPendingTarget() {
        pendingTarget = null;
        pendingTicks = 0;
        clearAttackCandidate();
    }

    private static void clearAttackCandidate() {
        attackCandidate = null;
        candidateDamageBaseline = 0.0;
        candidateTicks = 0;
    }

    private static boolean hasCobwebInHotbar(Player player) {
        if (player == null) return false;
        for (int slot = 0; slot < 9; slot++) {
            if (player.getInventory().getItem(slot).is(Items.COBWEB)) return true;
        }
        return false;
    }

    // Predict a short distance ahead using the target's current velocity.
    private static Vec3 predictedFeetPoint(Player target) {
        Vec3 velocity = target.getDeltaMovement();
        double leadTicks = 2.0;
        return new Vec3(
                target.getX() + velocity.x * leadTicks,
                target.getBoundingBox().minY + velocity.y * leadTicks + 0.15,
                target.getZ() + velocity.z * leadTicks);
    }

    // Fast, visible rotation with a configurable angular cap per tick.
    private static void aimAt(Player self, Player target) {
        Vec3 aimPoint = predictedFeetPoint(target);
        double dx = aimPoint.x - self.getX();
        double dy = aimPoint.y - self.getEyeY();
        double dz = aimPoint.z - self.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);

        float desiredYaw = (float) (Math.atan2(dz, dx) * 180.0 / Math.PI) - 90.0F;
        float desiredPitch = (float) (-Math.atan2(dy, horizontal) * 180.0 / Math.PI);

        // 8 to 30 degrees per tick; rotation remains visible rather than silent.
        float maxStep = 8.0F + (float) (aimSpeed / 100.0 * 22.0);
        float yawDelta = Mth.clamp(
                Mth.wrapDegrees(desiredYaw - self.getYRot()), -maxStep, maxStep);
        float pitchDelta = Mth.clamp(
                desiredPitch - self.getXRot(), -maxStep, maxStep);

        self.setYRot(self.getYRot() + yawDelta);
        self.setXRot(Mth.clamp(self.getXRot() + pitchDelta, -90.0F, 90.0F));
    }

    private static boolean isNearlyAimedAt(Player self, Player target) {
        Vec3 toTarget = predictedFeetPoint(target).subtract(self.getEyePosition()).normalize();
        return self.getLookAngle().dot(toTarget) >= 0.995;
    }

    private static void tryPlaceCobweb(Minecraft client, Player target) {
        long now = System.currentTimeMillis();
        if (now - lastWebAttempt < webDelayMs) return;

        LocalPlayer self = client.player;
        if (self == null || target == null) return;

        int cobwebSlot = -1;
        for (int slot = 0; slot < 9; slot++) {
            if (self.getInventory().getItem(slot).is(Items.COBWEB)) {
                cobwebSlot = slot;
                break;
            }
        }
        if (cobwebSlot < 0) return;

        Vec3 predictedFeet = predictedFeetPoint(target);
        BlockPos feetCell = BlockPos.containing(
                predictedFeet.x, predictedFeet.y - 0.10, predictedFeet.z);
        BlockPos support = feetCell.below();
        if (!client.level.getBlockState(feetCell).isAir()) return;

        int previousSlot = self.getInventory().getSelectedSlot();
        self.getInventory().setSelectedSlot(cobwebSlot);

        Vec3 hitLocation = Vec3.atCenterOf(support).add(0.0, 0.5, 0.0);
        BlockHitResult hit = new BlockHitResult(
                hitLocation, Direction.UP, support, false);
        client.gameMode.useItemOn(self, InteractionHand.MAIN_HAND, hit);

        self.getInventory().setSelectedSlot(previousSlot);
        lastWebAttempt = now;
    }

    private static void loadConfig() {
        if (!Files.exists(CONFIG)) return;
        Properties p = new Properties();
        try (Reader reader = Files.newBufferedReader(CONFIG)) {
            p.load(reader);
            autoAim = Boolean.parseBoolean(p.getProperty("autoAim", "true"));
            autoWeb = Boolean.parseBoolean(p.getProperty("autoWeb", "true"));
            aimSpeed = clamp(Double.parseDouble(p.getProperty("aimSpeed", "85")), 1, 100);
            targetRange = clamp(Double.parseDouble(p.getProperty("targetRange", "4")), 2, 8);
            webDelayMs = (int) clamp(
                    Integer.parseInt(p.getProperty("webDelayMs", "0")), 0, 500);
        } catch (IOException | NumberFormatException ignored) {
            // Keep safe defaults.
        }
    }

    public static void saveConfig() {
        Properties p = new Properties();
        p.setProperty("autoAim", Boolean.toString(autoAim));
        p.setProperty("autoWeb", Boolean.toString(autoWeb));
        p.setProperty("aimSpeed", Double.toString(aimSpeed));
        p.setProperty("targetRange", Double.toString(targetRange));
        p.setProperty("webDelayMs", Integer.toString(webDelayMs));
        try {
            Files.createDirectories(CONFIG.getParent());
            try (Writer writer = Files.newBufferedWriter(CONFIG)) {
                p.store(writer, "Auto Hit Web settings");
            }
        } catch (IOException ignored) {
            // Config failure does not prevent startup.
        }
    }

    private static double clamp(double value, double min, double max) {
        return Math.max(min, Math.min(max, value));
    }

    public static final class AutoHitWebScreen extends Screen {
        private AutoHitWebScreen() {
            super(Component.literal("Auto Hit Web"));
        }

        @Override
        protected void init() {
            int center = this.width / 2;
            int top = Math.max(34, this.height / 2 - 100);
            addRenderableWidget(Button.builder(autoAimLabel(), button -> {
                autoAim = !autoAim;
                button.setMessage(autoAimLabel());
                saveConfig();
            }).bounds(center - 112, top, 224, 20).build());
            addRenderableWidget(Button.builder(autoWebLabel(), button -> {
                autoWeb = !autoWeb;
                button.setMessage(autoWebLabel());
                saveConfig();
            }).bounds(center - 112, top + 25, 224, 20).build());
            addRenderableWidget(Button.builder(speedLabel(), button -> {
                aimSpeed = aimSpeed >= 100 ? 10 : aimSpeed + 10;
                button.setMessage(speedLabel());
                saveConfig();
            }).bounds(center - 112, top + 50, 224, 20).build());
            addRenderableWidget(Button.builder(rangeLabel(), button -> {
                targetRange = targetRange >= 8 ? 2 : targetRange + 1;
                button.setMessage(rangeLabel());
                saveConfig();
            }).bounds(center - 112, top + 75, 224, 20).build());
            addRenderableWidget(Button.builder(delayLabel(), button -> {
                webDelayMs = webDelayMs >= 500 ? 0 : webDelayMs + 50;
                button.setMessage(delayLabel());
                saveConfig();
            }).bounds(center - 112, top + 100, 224, 20).build());
            addRenderableWidget(Button.builder(Component.literal("Done"), button -> {
                saveConfig();
                Minecraft.getInstance().gui.setScreen(null);
            }).bounds(center - 112, top + 133, 224, 20).build());
        }

        private static Component autoAimLabel() {
            return Component.literal("Auto Aim: " + (autoAim ? "ON" : "OFF"));
        }
        private static Component autoWebLabel() {
            return Component.literal("Auto Web: " + (autoWeb ? "ON" : "OFF"));
        }
        private static Component speedLabel() {
            return Component.literal("Aim speed: " + (int) aimSpeed + "%  (tap to cycle)");
        }
        private static Component rangeLabel() {
            return Component.literal("Target range: " + (int) targetRange + " blocks");
        }
        private static Component delayLabel() {
            return Component.literal("Web delay: " + webDelayMs + " ms");
        }
        @Override
        public boolean isPauseScreen() {
            return false;
        }
    }
}