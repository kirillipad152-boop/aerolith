package dev.aerolith;

import java.util.concurrent.CopyOnWriteArrayList;
import javax.annotation.Nullable;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.PhysicsSteps;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/** Owned by a single loaded server level. No per-step objects on the no-listener path. */
final class StepHooks {
    private final CopyOnWriteArrayList<Entry> listeners = new CopyOnWriteArrayList<>();

    PhysicsSteps.Subscription listen(ServerLevel level, PhysicsSteps.Listener callback) {
        requireThread(level);
        Entry entry = new Entry(this, level, callback);
        listeners.add(entry);
        return entry;
    }

    // An add-on may retain a closed registration until shutdown: it must not pin an unloaded level or listener.
    private static final class Entry implements PhysicsSteps.Subscription {
        StepHooks owner;
        ServerLevel level;
        PhysicsSteps.Listener callback;

        Entry(StepHooks owner, ServerLevel level, PhysicsSteps.Listener callback) {
            this.owner = owner;
            this.level = level;
            this.callback = callback;
        }
        @Override public void close() {
            if (owner == null) return;
            requireThread(level);
            owner.listeners.remove(this);
            release();
        }

        void release() { owner = null; level = null; callback = null; }
    }

    static void requireThread(ServerLevel level) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Physics steps require the level's server thread");
    }

    static boolean within(Vec3 value, double max) {
        return value != null && Math.abs(value.x) <= max && Math.abs(value.y) <= max && Math.abs(value.z) <= max;
    }

    // Match native bound_impulse. Checking in Java keeps malformed add-on data out of the worker.
    static final double MAX_WORLD_COORD = 32_000_000;
    static final double MAX_IMPULSE = 1.0e15;

    void clear() {
        for (Entry entry : listeners) entry.release();
        listeners.clear();
    }

    void beforeSubmit(ServerLevel level, WorldPhysics physics, long step, long tick) {
        if (listeners.isEmpty()) return;
        // One shared budget; a fresh facade for each listener so a retained facade cannot regain access later.
        Budget budget = new Budget();
        for (Entry entry : listeners) {
            if (entry.callback == null) continue;
            Input input = new Input(level, physics, step, tick, budget);
            try {
                entry.callback.beforeSubmit(input);
            } catch (RuntimeException | LinkageError error) {
                entry.close();
                Aerolith.LOG.warn("Removed an Aerolith before-submit listener that failed in {}", level.dimension().identifier(), error);
            } finally {
                input.open = false;
            }
        }
    }

    private static final class Budget { int used; }

    private static final class Input implements PhysicsSteps.Input {
        final ServerLevel level;
        final WorldPhysics physics;
        final long step, tick;
        final Budget budget;
        boolean open = true;
        Input(ServerLevel level, WorldPhysics physics, long step, long tick, Budget budget) {
            this.level = level;
            this.physics = physics;
            this.step = step;
            this.tick = tick;
            this.budget = budget;
        }
        @Override public ServerLevel level() { return level; }
        @Override public long sequence() { return step; }
        @Override public long submittedGameTick() { return tick; }

        @Override public PhysicsSteps.Result forceAtCenter(CraftHandle craft, Vec3 force) {
            return apply(craft, force, null, true);
        }
        @Override public PhysicsSteps.Result forceAt(CraftHandle craft, Vec3 force, Vec3 point) {
            return apply(craft, force, point, false);
        }
        private PhysicsSteps.Result apply(CraftHandle craft, Vec3 force, @Nullable Vec3 point, boolean center) {
            if (!level.getServer().isSameThread()) return PhysicsSteps.Result.WRONG_THREAD;
            if (!open) return PhysicsSteps.Result.EXPIRED;
            if (craft == null || !within(force, MAX_IMPULSE / PhysicsSteps.STEP_SECONDS)
                    || (!center && !within(point, MAX_WORLD_COORD))) return PhysicsSteps.Result.INVALID_INPUT;
            if (budget.used >= PhysicsSteps.MAX_FORCES_PER_LEVEL) return PhysicsSteps.Result.LEVEL_LIMIT;
            var result = physics.acceptStepForce(craft.entity(), force, point, step);
            if (result == PhysicsSteps.Result.APPLIED) budget.used++;
            return result;
        }
    }
}
