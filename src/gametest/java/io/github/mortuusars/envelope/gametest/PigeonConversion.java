package io.github.mortuusars.envelope.gametest;

import io.github.mortuusars.envelope.Config;
import io.github.mortuusars.envelope.Envelope;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Port tests (1.21.11): pigeons turn into charred pigeons in the Nether and back in the Overworld, only while the
 * server config allows it. The birds are ticked by the world itself; only the waiting time is shortened.
 */
final class PigeonConversion {
    private static final int CONVERT_TICKS = 5;
    // How long a bird that must not convert is watched
    private static final int WATCHED_TICKS = 40;

    private PigeonConversion() {
    }

    static void run(ClientGameTestContext context, TestSingleplayerContext singleplayer, Path results, List<String> problems) {
        List<String> lines = new ArrayList<>();
        EntityType<? extends Mob> pigeon = Envelope.EntityTypes.PIGEON.get();
        EntityType<? extends Mob> charred = Envelope.EntityTypes.CHARRED_PIGEON.get();

        int pigeonTicks = Config.Server.PIGEON_CONVERT_INTO_CHARRED_TICKS.get();
        int charredTicks = Config.Server.CHARRED_PIGEON_CONVERT_INTO_REGULAR_TICKS.get();
        boolean pigeonConverts = Config.Server.PIGEON_CONVERT_INTO_CHARRED.get();
        boolean charredConverts = Config.Server.CHARRED_PIGEON_CONVERT_INTO_REGULAR.get();
        try {
            singleplayer.getServer().runOnServer(server -> {
                Config.Server.PIGEON_CONVERT_INTO_CHARRED_TICKS.set(CONVERT_TICKS);
                Config.Server.CHARRED_PIGEON_CONVERT_INTO_REGULAR_TICKS.set(CONVERT_TICKS);
            });
            for (boolean enabled : new boolean[]{true, false}) {
                singleplayer.getServer().runOnServer(server -> {
                    Config.Server.PIGEON_CONVERT_INTO_CHARRED.set(enabled);
                    Config.Server.CHARRED_PIGEON_CONVERT_INTO_REGULAR.set(enabled);
                });
                String config = ", config " + (enabled ? "on" : "off");
                check(context, singleplayer, lines, problems, "pigeon in the Nether" + config,
                      Level.NETHER, pigeon, enabled ? charred : pigeon);
                check(context, singleplayer, lines, problems, "charred pigeon in the Overworld" + config,
                      Level.OVERWORLD, charred, enabled ? pigeon : charred);
            }
        } finally {
            singleplayer.getServer().runOnServer(server -> {
                Config.Server.PIGEON_CONVERT_INTO_CHARRED_TICKS.set(pigeonTicks);
                Config.Server.CHARRED_PIGEON_CONVERT_INTO_REGULAR_TICKS.set(charredTicks);
                Config.Server.PIGEON_CONVERT_INTO_CHARRED.set(pigeonConverts);
                Config.Server.CHARRED_PIGEON_CONVERT_INTO_REGULAR.set(charredConverts);
            });
        }
        EnvelopeClientGameTest.write(results.resolve("pigeon_conversion.txt"), lines);
    }

    private static void check(ClientGameTestContext context, TestSingleplayerContext singleplayer, List<String> lines,
                              List<String> problems, String name, ResourceKey<Level> dimension,
                              EntityType<? extends Mob> spawned, EntityType<? extends Mob> expected) {
        String failure;
        try {
            singleplayer.getServer().runOnServer(server -> spawn(server, dimension, spawned));
            List<Entity> birds = List.of();
            for (int waited = 0; waited < 600; waited++) {
                context.waitTick();
                birds = singleplayer.getServer().computeOnServer(server -> birds(server, dimension));
                // Empty at first: a Nether chunk loads in the background, and its entities are not listed until it is ready
                if (birds.isEmpty()) continue;
                if (birds.size() > 1 || birds.getFirst().getType() != spawned || birds.getFirst().tickCount >= WATCHED_TICKS) {
                    break;
                }
            }
            if (birds.size() != 1) {
                failure = "expected one bird, found " + birds;
            } else if (birds.getFirst().getType() != expected) {
                failure = "expected " + expected + ", found " + birds.getFirst() + " after " + birds.getFirst().tickCount + " ticks";
            } else if (expected == spawned && birds.getFirst().tickCount < WATCHED_TICKS) {
                failure = "the bird was not ticked long enough to tell: " + birds.getFirst().tickCount + " ticks";
            } else {
                failure = null;
            }
        } catch (Throwable e) {
            failure = "threw " + e;
        } finally {
            singleplayer.getServer().runOnServer(server -> cleanUp(server, dimension));
        }
        lines.add((failure == null ? "OK    " : "FAIL  ") + name + " -> " + expected + (failure == null ? "" : ": " + failure));
        if (failure != null) {
            problems.add("pigeon conversion: " + name + ": " + failure);
        }
    }

    private static final BlockPos CENTER = new BlockPos(8, 100, 8);

    // A closed room, so the bird stays in a chunk that is kept loaded and nothing else touches it
    private static void spawn(MinecraftServer server, ResourceKey<Level> dimension, EntityType<? extends Mob> type) {
        ServerLevel level = server.getLevel(dimension);
        level.setChunkForced(CENTER.getX() >> 4, CENTER.getZ() >> 4, true);
        for (BlockPos pos : BlockPos.betweenClosed(CENTER.offset(-3, -3, -3), CENTER.offset(3, 3, 3))) {
            boolean wall = Math.abs(pos.getX() - CENTER.getX()) == 3 || Math.abs(pos.getY() - CENTER.getY()) == 3
                  || Math.abs(pos.getZ() - CENTER.getZ()) == 3;
            level.setBlock(pos, (wall ? Blocks.GLASS : Blocks.AIR).defaultBlockState(), 2);
        }
        Mob mob = type.create(level, EntitySpawnReason.COMMAND);
        mob.setPos(CENTER.getX() + 0.5, CENTER.getY(), CENTER.getZ() + 0.5);
        mob.setPersistenceRequired();
        level.addFreshEntity(mob);
    }

    private static List<Entity> birds(MinecraftServer server, ResourceKey<Level> dimension) {
        return List.copyOf(server.getLevel(dimension).getEntitiesOfClass(Mob.class, new AABB(CENTER).inflate(3)));
    }

    private static void cleanUp(MinecraftServer server, ResourceKey<Level> dimension) {
        ServerLevel level = server.getLevel(dimension);
        birds(server, dimension).forEach(Entity::discard);
        for (BlockPos pos : BlockPos.betweenClosed(CENTER.offset(-3, -3, -3), CENTER.offset(3, 3, 3))) {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), 2);
        }
        level.setChunkForced(CENTER.getX() >> 4, CENTER.getZ() >> 4, false);
    }
}
