package com.worlddestroyer;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.SpawnReason;
import net.minecraft.entity.mob.WardenEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.text.Style;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.world.Heightmap;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Second rod: Orbital Warden Cannon.
 * Completely separate from the World Destroyer (own class, own command, own item tag).
 */
public class OrbitalWardenCannon implements ModInitializer {

    private static final String TAG = "orbital_warden_cannon";

    // ---- tweak these ----
    private static final int WARDEN_COUNT = 30;
    private static final int DURATION_TICKS = 600;     // 30 seconds (20 ticks = 1 second)
    private static final int DROP_HEIGHT = 40;         // blocks above the player they fall from
    private static final int SPREAD = 15;              // how far around the player they spawn
    private static final int ANGER_RANGE = 40;         // how far they look for targets
    // ---------------------

    private static final List<ActiveStrike> ACTIVE = new ArrayList<>();

    @Override
    public void onInitialize() {
        // /orbitalwardencannon -> gives you the rod
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("orbitalwardencannon").executes(ctx -> {
                    ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                    player.getInventory().offerOrDrop(createRod());
                    ctx.getSource().sendFeedback(() -> Text.literal("You received the Orbital Warden Cannon."), false);
                    return 1;
                })));

        // Right-click ("pull") with the rod
        UseItemCallback.EVENT.register((player, world, hand) -> {
            ItemStack stack = player.getStackInHand(hand);
            if (!isCannon(stack)) {
                return ActionResult.PASS;
            }
            if (world.isClient()) {
                return ActionResult.SUCCESS;
            }
            ServerWorld serverWorld = (ServerWorld) world;

            // the rod breaks
            player.setStackInHand(hand, ItemStack.EMPTY);
            serverWorld.playSound(null, player.getX(), player.getY(), player.getZ(),
                    SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.PLAYERS, 3.0f, 0.5f);

            ACTIVE.add(ActiveStrike.create(serverWorld, player.getX(), player.getY(), player.getZ()));
            return ActionResult.SUCCESS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            Iterator<ActiveStrike> it = ACTIVE.iterator();
            while (it.hasNext()) {
                if (it.next().tick()) {
                    it.remove();
                }
            }
        });

        // Don't leave real wardens in the save if the server stops mid-event
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (ActiveStrike s : ACTIVE) {
                s.removeAll(false);
            }
            ACTIVE.clear();
        });
    }

    private static ItemStack createRod() {
        ItemStack stack = new ItemStack(Items.FISHING_ROD);
        stack.set(DataComponentTypes.CUSTOM_NAME,
                Text.literal("Orbital Warden Cannon")
                        .setStyle(Style.EMPTY.withColor(Formatting.DARK_AQUA).withBold(true).withItalic(false)));
        stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        NbtCompound nbt = new NbtCompound();
        nbt.putBoolean(TAG, true);
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
        return stack;
    }

    private static boolean isCannon(ItemStack stack) {
        if (!stack.isOf(Items.FISHING_ROD)) {
            return false;
        }
        NbtComponent data = stack.get(DataComponentTypes.CUSTOM_DATA);
        return data != null && data.copyNbt().contains(TAG);
    }

    /** One running strike: drops the wardens, keeps them angry, removes them after 30 seconds. */
    private static class ActiveStrike {
        private final ServerWorld world;
        private final List<WardenEntity> wardens = new ArrayList<>();
        private int ticksLeft = DURATION_TICKS;

        private ActiveStrike(ServerWorld world) {
            this.world = world;
        }

        static ActiveStrike create(ServerWorld world, double px, double py, double pz) {
            ActiveStrike strike = new ActiveStrike(world);

            for (int i = 0; i < WARDEN_COUNT; i++) {
                int x = (int) Math.floor(px) + world.getRandom().nextInt(SPREAD * 2 + 1) - SPREAD;
                int z = (int) Math.floor(pz) + world.getRandom().nextInt(SPREAD * 2 + 1) - SPREAD;

                // fall from DROP_HEIGHT above the player, or above the ground if the player is underground
                int ground = world.getTopY(Heightmap.Type.MOTION_BLOCKING, x, z);
                int y = Math.max((int) py + DROP_HEIGHT, ground + 25);
                y = Math.min(y, world.getTopYInclusive() - 3);

                WardenEntity warden = EntityType.WARDEN.spawn(world, new BlockPos(x, y, z), SpawnReason.COMMAND);
                if (warden != null) {
                    strike.wardens.add(warden);
                }
            }

            world.playSound(null, px, py, pz,
                    SoundEvents.ENTITY_WARDEN_ROAR, SoundCategory.HOSTILE, 4.0f, 0.7f);
            return strike;
        }

        /** @return true when finished and removed */
        boolean tick() {
            // every second, make every warden furious at the nearest thing that isn't a warden
            if (ticksLeft % 20 == 0) {
                for (WardenEntity w : wardens) {
                    if (w.isRemoved() || !w.isAlive()) {
                        continue;
                    }
                    Box box = w.getBoundingBox().expand(ANGER_RANGE);
                    LivingEntity nearest = null;
                    double best = Double.MAX_VALUE;
                    for (LivingEntity e : world.getEntitiesByClass(LivingEntity.class, box,
                            e -> e.isAlive() && !(e instanceof WardenEntity))) {
                        double d = w.squaredDistanceTo(e);
                        if (d < best) {
                            best = d;
                            nearest = e;
                        }
                    }
                    if (nearest != null) {
                        w.increaseAngerAt(nearest, 150, false);
                    }
                }
            }

            if (--ticksLeft <= 0) {
                removeAll(true);
                return true;
            }
            return false;
        }

        void removeAll(boolean effects) {
            for (WardenEntity w : wardens) {
                if (w.isRemoved()) {
                    continue;
                }
                if (effects) {
                    world.spawnParticles(ParticleTypes.POOF, w.getX(), w.getY() + 1.5, w.getZ(),
                            30, 0.8, 1.2, 0.8, 0.05);
                    world.playSound(null, w.getX(), w.getY(), w.getZ(),
                            SoundEvents.ENTITY_ENDERMAN_TELEPORT, SoundCategory.HOSTILE, 1.5f, 0.5f);
                }
                w.discard();
            }
            wardens.clear();
        }
    }
}
