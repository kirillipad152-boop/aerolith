package dev.aerolith.api;

import java.util.Objects;
import javax.annotation.Nullable;
import dev.aerolith.InternalApi;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/** Server-side Minecraft physics clock and bounded, same-step force submissions. */
public final class PhysicsSteps {
    private PhysicsSteps() {}

    /** Fixed simulated duration, not elapsed wall-clock time or a game tick that may have been skipped. */
    public static final double STEP_SECONDS = 0.05;
    public static final int MAX_FORCES_PER_CRAFT = 64;
    public static final int MAX_FORCES_PER_LEVEL = 4096;

    /** Level-wide completion, including successful steps in which no craft produced a new pose. */
    public record Accepted(long sequence, long submittedGameTick, long acceptedGameTick) {
        /** Time since submission, including time the worker was late. */
        public long ageTicks(long currentGameTick) { return Math.max(0, currentGameTick - submittedGameTick); }
        /** Time since publication on the server thread. */
        public long acceptanceAgeTicks(long currentGameTick) { return Math.max(0, currentGameTick - acceptedGameTick); }
    }

    /**
     * Nonblocking. Null before the level's first completed step or while the engine has no valid completion.
     * Sequence numbers are local to this loaded level, not saved identifiers. For an individual body's pose
     * read {@link CraftHandle#flightTelemetry()}; a sleeping body's pose can be older than this clock.
     */
    @Nullable public static Accepted latestAccepted(ServerLevel level) {
        return InternalApi.latestAcceptedStep(Objects.requireNonNull(level, "level"));
    }

    @FunctionalInterface public interface Listener {
        void beforeSubmit(Input input);
    }

    @FunctionalInterface public interface Subscription extends AutoCloseable {
        /** Unregister (idempotent). Use the owning server thread. */
        @Override void close();
    }

    public enum Result {
        /** The specified native body received the load for this step, not a promise of a later pose. */
        APPLIED, INVALID_INPUT, INACTIVE_BODY, BODY_LIMIT, LEVEL_LIMIT, EXPIRED, WRONG_THREAD, ENGINE_UNAVAILABLE
    }

    /** A one-callback input window. Force components are world-space newtons, points are world-space blocks. */
    public interface Input {
        ServerLevel level();
        long sequence();
        long submittedGameTick();
        Result forceAtCenter(CraftHandle craft, Vec3 force);
        Result forceAt(CraftHandle craft, Vec3 force, Vec3 worldPoint);
    }

    /**
     * Subscribe on this level's server thread. Aerolith calls once just before a native step is submitted,
     * after ordinary queued pushes and terrain synchronization, never on a skipped/late game tick.
     * Use the input methods, not general world mutations, within the callback. Force is spread across the
     * fixed physics step. Loads already applied are not rolled back if the listener later throws.
     * A listener throwing a runtime or linkage exception is logged and unsubscribed; other listeners continue.
     * Unsubscribing prevents later calls; level unload drops all registrations.
     */
    public static Subscription listen(ServerLevel level, Listener listener) {
        return InternalApi.listenBeforeStep(Objects.requireNonNull(level, "level"), Objects.requireNonNull(listener, "listener"));
    }
}
