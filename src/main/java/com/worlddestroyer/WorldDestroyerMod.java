package com.worlddestroyer;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseItemCallback;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.NetherPortalBlock;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.NbtComponent;
import net.minecraft.entity.TntEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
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
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class WorldDestroyerMod implements ModInitializer {

    public static final String MOD_ID = "world_destroyer";
    private static final String TAG = "world_destroyer";

    // ---- tweak these ----
    private static final int DURATION_TICKS = 300;      // 15 seconds (20 ticks = 1 second)
    private static final int TNT_PER_TICK = 16;         // 16 * 300 = 4800 TNT total (lower this if your game lags)
    private static final int HEIGHT_ABOVE_PLAYER = 20;  // blocks above the player
    private static final int INNER_WIDTH = 4;           // portal opening size
    private static final int INNER_HEIGHT = 5;
    private static final double MIN_SPEED = 1.0;
    private static final double MAX_SPEED = 1.8;
    private static final int MIN_FUSE = 60;
    private static final int MAX_FUSE = 120;
    // ---------------------

    private static final List<ActivePortal> ACTIVE = new ArrayList<>();

    @Override
    public void onInitialize() {
        // /worlddestroyer -> gives you the rod
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(CommandManager.literal("worlddestroyer").executes(ctx -> {
                    ServerPlayerEntity player = ctx.getSource().getPlayerOrThrow();
                    player.getInventory().offerOrDrop(createRod());
                    ctx.getSource().sendFeedback(() -> Text.literal("You received the World Destroyer."), false);
                    return 1;
                })));

        // Right-click ("pull") with the rod
        UseItemCallback.EVENT.register((player, world, hand) -> {
            ItemStack stack = player.getStackInHand(hand);
            if (!isWorldDestroyer(stack)) {
                return ActionResult.PASS;
            }
            if (world.isClient()) {
                return ActionResult.SUCCESS;
            }
            ServerWorld serverWorld = (ServerWorld) world;

            // the rod breaks
            player.setStackInHand(hand, ItemStack.EMPTY);
            serverWorld.playSound(null, player.getX(), player.getY(), player.getZ(),
                    SoundEvents.ENTITY_LIGHTNING_BOLT_THUNDER, SoundCategory.PLAYERS, 2.0f, 0.6f);

            // portal opens above the player
            BlockPos base = BlockPos.ofFloored(player.getX(), player.getY() + HEIGHT_ABOVE_PLAYER, player.getZ());
            ACTIVE.add(ActivePortal.create(serverWorld, base));
            return ActionResult.SUCCESS;
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            Iterator<ActivePortal> it = ACTIVE.iterator();
            while (it.hasNext()) {
                ActivePortal p = it.next();
                if (p.tick()) {
                    it.remove();
                }
            }
        });

        // Don't leave floating portals behind if the server shuts down mid-event
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (ActivePortal p : ACTIVE) {
                p.restore();
            }
            ACTIVE.clear();
        });
    }

    private static ItemStack createRod() {
        ItemStack stack = new ItemStack(Items.FISHING_ROD);
        stack.set(DataComponentTypes.CUSTOM_NAME,
                Text.literal("World Destroyer")
                        .setStyle(Style.EMPTY.withColor(Formatting.DARK_PURPLE).withBold(true).withItalic(false)));
        stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        NbtCompound nbt = new NbtCompound();
        nbt.putBoolean(TAG, true);
        stack.set(DataComponentTypes.CUSTOM_DATA, NbtComponent.of(nbt));
        return stack;
    }

    private static boolean isWorldDestroyer(ItemStack stack) {
        if (!stack.isOf(Items.FISHING_ROD)) {
            return false;
        }
        NbtComponent data = stack.get(DataComponentTypes.CUSTOM_DATA);
        return data != null && data.copyNbt().contains(TAG);
    }

    /** One running portal: builds it, rains TNT for DURATION_TICKS, then removes it. */
    private static class ActivePortal {
        private final ServerWorld world;
        private final Map<BlockPos, BlockState> saved = new LinkedHashMap<>();
        private final Vec3d center;
        private final double halfX; // half the frame width + margin
        private final double halfY; // half the frame height + margin
        private final double halfZ; // half the frame thickness + margin
        private int ticksLeft = DURATION_TICKS;

        private ActivePortal(ServerWorld world, Vec3d center, double halfX, double halfY, double halfZ) {
            this.world = world;
            this.center = center;
            this.halfX = halfX;
            this.halfY = halfY;
            this.halfZ = halfZ;
        }

        static ActivePortal create(ServerWorld world, BlockPos requestedBase) {
            int frameW = INNER_WIDTH + 2;
            int frameH = INNER_HEIGHT + 2;

            // keep the whole portal inside the build height
            int maxBaseY = world.getTopYInclusive() - frameH;
            int baseY = Math.min(requestedBase.getY(), maxBaseY);
            BlockPos origin = new BlockPos(requestedBase.getX() - frameW / 2, baseY, requestedBase.getZ());

            Vec3d center = new Vec3d(
                    origin.getX() + frameW / 2.0,
                    origin.getY() + frameH / 2.0,
                    origin.getZ() + 0.5);

            // invisible box just outside the obsidian frame; TNT starts on its surface so the frame can't block it
            double margin = 0.8;
            ActivePortal portal = new ActivePortal(world, center,
                    frameW / 2.0 + margin, frameH / 2.0 + margin, 0.5 + margin);

            BlockState obsidian = Blocks.OBSIDIAN.getDefaultState();
            BlockState portalState = Blocks.NETHER_PORTAL.getDefaultState()
                    .with(NetherPortalBlock.AXIS, Direction.Axis.X);

            for (int x = 0; x < frameW; x++) {
                for (int y = 0; y < frameH; y++) {
                    BlockPos pos = origin.add(x, y, 0);
                    boolean edge = x == 0 || x == frameW - 1 || y == 0 || y == frameH - 1;
                    portal.saved.put(pos, world.getBlockState(pos));
                    // flag 2 = send to clients, but skip neighbour updates so the portal doesn't pop itself
                    world.setBlockState(pos, edge ? obsidian : portalState, Block.NOTIFY_LISTENERS);
                }
            }

            world.playSound(null, center.x, center.y, center.z,
                    SoundEvents.BLOCK_PORTAL_TRIGGER, SoundCategory.BLOCKS, 2.0f, 0.8f);
            return portal;
        }

        /** @return true when finished and removed */
        boolean tick() {
            Random random = world.getRandom();

            for (int i = 0; i < TNT_PER_TICK; i++) {
                // random direction on a sphere
                Vec3d dir = new Vec3d(random.nextGaussian(), random.nextGaussian(), random.nextGaussian());
                if (dir.lengthSquared() < 1.0E-6) {
                    dir = new Vec3d(0, 1, 0);
                }
                dir = dir.normalize().multiply(MIN_SPEED + random.nextDouble() * (MAX_SPEED - MIN_SPEED));

                // start point = where this direction leaves the box around the frame
                Vec3d unit = dir.normalize();
                double t = Math.min(halfX / Math.max(Math.abs(unit.x), 1.0E-6),
                        Math.min(halfY / Math.max(Math.abs(unit.y), 1.0E-6),
                                halfZ / Math.max(Math.abs(unit.z), 1.0E-6)));
                Vec3d start = center.add(unit.multiply(t));

                TntEntity tnt = new TntEntity(world, start.x, start.y, start.z, null);
                tnt.setFuse(MIN_FUSE + random.nextInt(MAX_FUSE - MIN_FUSE + 1));
                tnt.setPortalCooldown(400); // so the TNT doesn't get teleported by the portal
                tnt.setVelocity(dir);
                world.spawnEntity(tnt);
            }

            if (--ticksLeft <= 0) {
                restore();
                world.playSound(null, center.x, center.y, center.z,
                        SoundEvents.BLOCK_GLASS_BREAK, SoundCategory.BLOCKS, 3.0f, 0.5f);
                return true;
            }
            return false;
        }

        /** Put back whatever was there before (normally air). */
        void restore() {
            for (Map.Entry<BlockPos, BlockState> e : saved.entrySet()) {
                world.setBlockState(e.getKey(), e.getValue(), Block.NOTIFY_LISTENERS);
            }
            saved.clear();
        }
    }
}
