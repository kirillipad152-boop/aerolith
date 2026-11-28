package dev.aerolith;

import java.util.IdentityHashMap;
import java.util.Map;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftHandle;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** An operator's live check of flight and scheduled plot ticks outside loaded world chunks. */
@EventBusSubscriber(modid = Aerolith.ID)
final class FlightTest {
    private static final int SPEED = 800;
    private static final int DISTANCE = 64;
    private static final int TIMEOUT = 100;
    private static final Map<ServerLevel, FlightTest> RUNNING = new IdentityHashMap<>();

    private final CommandSourceStack source;
    private final CraftHandle craft;
    private final Vec3 start;
    private Vec3 previous;
    private int ticks;

    private FlightTest(CommandSourceStack source, CraftHandle craft) {
        this.source = source;
        this.craft = craft;
        this.start = craft.position();
        this.previous = start;
    }

    static int start(CommandSourceStack source) {
        ServerLevel level = source.getLevel();
        if (RUNNING.containsKey(level)) return fail(source, "running");
        BlockPos origin = BlockPos.containing(source.getPosition()).atY(level.getMaxY() + 64);
        for (int offset = 1_024; offset <= 16_384; offset *= 2) {
            for (Direction direction : Direction.Plane.HORIZONTAL) {
                Vec3 start = Vec3.atCenterOf(origin.relative(direction, offset));
                Vec3 heading = new Vec3(direction.getStepX(), 0, direction.getStepZ());
                Vec3 end = start.add(heading.scale(256));
                AABB corridor = new AABB(start, end).inflate(2);
                if (!level.getWorldBorder().isWithinBounds(corridor) || !unloaded(level, corridor)
                        || HullCollisions.overlapsCraft(level, corridor, null)) continue;

                var handle = AerolithApi.createFromBlocks(level, Map.of(BlockPos.ZERO,
                        Blocks.REDSTONE_LAMP.defaultBlockState().setValue(BlockStateProperties.LIT, true)), start, null);
                if (handle.isEmpty()) return fail(source, "create");
                CraftHandle craft = handle.get();
                if (!craft.setLoadsChunks(false) || !craft.setLinearVelocity(heading.scale(SPEED))) {
                    craft.entity().discard();
                    return fail(source, "create");
                }
                CraftEntity entity = craft.entity();
                entity.plotLevel().scheduleTick(entity.plotPos(BlockPos.ZERO), Blocks.REDSTONE_LAMP, 4);
                RUNNING.put(level, new FlightTest(source, craft));
                BlockPos pos = BlockPos.containing(start);
                source.sendSuccess(() -> Component.translatable("message.aerolith.testflight_started",
                        pos.getX(), pos.getY(), pos.getZ(), SPEED), false);
                return 1;
            }
        }
        return fail(source, "no_room");
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        RUNNING.values().removeIf(FlightTest::check);
    }

    @SubscribeEvent
    public static void stopping(ServerStoppingEvent event) {
        RUNNING.values().forEach(test -> test.craft.entity().discard());
        RUNNING.clear();
    }

    private boolean check() {
        ticks++;
        Vec3 current = craft.position();
        double distance = current.subtract(start).horizontalDistance();
        var lamp = craft.getBlockState(BlockPos.ZERO);
        String failure = null;
        if (!craft.isValid() || lamp == null || !lamp.is(Blocks.REDSTONE_LAMP)) failure = "lost";
        else if (!unloaded(source.getLevel(), new AABB(previous, current).inflate(0.5))) failure = "loaded";
        else if (distance >= DISTANCE && craft.isSimulated() && !lamp.getValue(BlockStateProperties.LIT)) {
            source.sendSuccess(() -> Component.translatable("message.aerolith.testflight_passed", Math.round(distance), ticks), false);
            craft.entity().discard();
            return true;
        } else if (ticks >= TIMEOUT) failure = "timeout";
        if (failure == null) {
            previous = current;
            return false;
        }
        craft.entity().discard();
        fail(source, failure);
        return true;
    }

    private static boolean unloaded(ServerLevel level, AABB path) {
        ChunkPos first = ChunkPos.containing(BlockPos.containing(path.getMinPosition()));
        ChunkPos last = ChunkPos.containing(BlockPos.containing(path.getMaxPosition()));
        for (int x = first.x(); x <= last.x(); x++) {
            for (int z = first.z(); z <= last.z(); z++) {
                if (level.getChunkSource().getChunkNow(x, z) != null) return false;
            }
        }
        return true;
    }

    private static int fail(CommandSourceStack source, String reason) {
        source.sendFailure(Component.translatable("message.aerolith.testflight_" + reason));
        return 0;
    }
}
