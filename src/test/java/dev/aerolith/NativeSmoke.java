package dev.aerolith;

final class NativeSmoke {
    public static void main(String[] args) {
        long world = NativePhysics.createWorld();
        if (world == 0) {
            throw new AssertionError("JNI returned a null world handle");
        }
        try {
            NativePhysics.setTerrain(world, 0, new double[] {0, -0.5, 0, 4, 0.5, 4, 0.65, 0});
            NativePhysics.setWater(world, 1, new double[0]);
            long body = NativePhysics.addBody(world, new double[] {0, 5, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0},
                    new double[] {0, 0, 0, 0.5, 0.5, 0.5, -1, 0}, new double[] {0.65},
                    new double[] {0, 0, 0, 0.5, 0.5, 0.5, 480}, new double[0]);
            NativePhysics.setThrottle(world, body, 0);
            NativePhysics.setControls(world, body, 0, 0, 0);
            NativePhysics.setFlaps(world, body, 0.5);
            NativePhysics.impulse(world, body, 480, 0, 0);
            NativePhysics.loadAt(world, body, 0, -1, 0, 0, 5.5, 0, true);
            double[] state = NativePhysics.step(world, 0, 0, 0);
            if (state.length != NativePhysics.RECORD || state[0] != body || Math.abs(state[1] - 0.05) > 1e-8 || !(state[2] < 5)
                    || state[NativePhysics.RECORD - 1] != 0) {
                throw new AssertionError("The packaged native library did not deliver the expected body state");
            }
            NativePhysics.setActive(world, body, false);
            if (NativePhysics.step(world, 0, 0, 0).length != 0) {
                throw new AssertionError("An inactive body moved");
            }
            NativePhysics.setActive(world, body, true);
            NativePhysics.wake(world, body);
            double[] later = NativePhysics.step(world, 0, 0, 0);
            if (later.length != NativePhysics.RECORD || !(later[9] < state[9]) || Math.abs(later[8] - state[8]) > 1e-8) {
                throw new AssertionError("An inactive body lost momentum");
            }
            NativePhysics.staffPull(world, body, 0, 0, 0, 0, 0.7071067811865476, 0, 0.7071067811865476);
            double[] turning = NativePhysics.step(world, 0, 0, 0);
            if (turning.length != NativePhysics.RECORD || !(turning[5] > 0 && turning[12] > 0)) {
                throw new AssertionError("The staff did not turn the body through the solver");
            }
            NativePhysics.setEnvironment(world, new double[10]);
            NativePhysics.setFlightBounds(world, -1_000, -1_000, -1_000, 1_000, 1_000, 1_000);
            NativePhysics.setSpeedLimit(world, body, 24_000);
            NativePhysics.setLinearVelocity(world, body, 24_000, 0, 0);
            double[] space = NativePhysics.step(world, 0, 0, 0);
            if (space.length != NativePhysics.RECORD || Math.abs(space[1] - 1_000) > 1e-6
                    || Math.abs(space[2] - turning[2]) > 1e-6) {
                throw new AssertionError("Fast vacuum flight did not respect the world's boundary");
            }
            NativePhysics.removeBody(world, body);
            try {
                NativePhysics.setThrottle(world, body, 0);
                throw new AssertionError("A stale handle was accepted");
            } catch (IllegalArgumentException expected) {
                // Unknown handles must be rejected by JNI without dereferencing them.
            }
            NativePhysics.setEnvironment(world, new double[] {0, 0, -9.81, 0, 0, 0, 1.225, 0, 0, 1_000});
            long panel = NativePhysics.addBody(world, new double[] {0, 40, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0},
                    new double[] {0, 0, 0, .5, .5, .5, .5, 0}, new double[0],
                    new double[] {0, 0, 0, .5, .5, .5, 480}, new double[] {0, .5, 0, 0, 1, 0, 0, 1});
            double[] samples = NativePhysics.stepWithAirLoads(world, -20, 0, 0, new long[] {panel});
            int first = 1 + (int) samples[0];
            if (samples.length != first + 8 || samples[first] != panel || samples[first + 1] != 1
                    || samples[first + 2] != 0.5 || !(samples[first + 5] < -100)) {
                throw new AssertionError("The native aerodynamic load did not reach the telemetry");
            }
            NativePhysics.setEnvironment(world, new double[] {0, 0, -9.81, 0, 0, 0, 1.225, 0, 5, 1_000, 30});
            NativePhysics.setLinearVelocity(world, panel, 0, 0, 0);
            NativePhysics.loadAtCenter(world, panel, 0, 480 * 9.81 * 0.05, 0);
            double[] hovering = NativePhysics.step(world, -20, 0, 0);
            if (Math.abs(hovering[8]) > 1e-8 || Math.abs(hovering[9]) > 1e-8
                    || Math.abs(hovering[2] - samples[3]) > 1e-8) {
                throw new AssertionError("The native center load did not cancel gravity in vacuum");
            }
            NativePhysics.removeBody(world, panel);
            checkExtraMass(world);
            checkDocking(world);
            checkGas();
            checkCapacity(world);
        } finally {
            NativePhysics.destroyWorld(world);
        }
    }

    private static void checkExtraMass(long world) {
        NativePhysics.setEnvironment(world, new double[10]);
        double[] pose = {0, 800, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0};
        long body = NativePhysics.addBody(world, pose, new double[] {0, 0, 0, .5, .5, .5, .65, 0}, new double[0],
                new double[] {0, 0, 0, .5, .5, .5, 100}, new double[0]);
        NativePhysics.setExtraMass(world, body, new double[] {0, 2, 0, .5, .5, .5, 300});
        NativePhysics.impulse(world, body, 800, 0, 0);
        double[] heavy = NativePhysics.step(world, 0, 0, 0);
        if (heavy.length != NativePhysics.RECORD || Math.abs(heavy[8] - 2) > 1e-9) {
            throw new AssertionError("The added mass did not reach the engine: vx=" + (heavy.length > 8 ? heavy[8] : Double.NaN));
        }
        NativePhysics.setExtraMass(world, body, new double[0]);
        NativePhysics.impulse(world, body, 100, 0, 0);
        double[] light = NativePhysics.step(world, 0, 0, 0);
        if (light.length != NativePhysics.RECORD || Math.abs(light[8] - 3) > 1e-9) {
            throw new AssertionError("Taking the added mass away did not reach the engine: vx=" + (light.length > 8 ? light[8] : Double.NaN));
        }
        try {
            NativePhysics.setExtraMass(world, body, new double[] {0, 0, 0, .5, .5, .5, 0});
            throw new AssertionError("A massless part was accepted");
        } catch (IllegalArgumentException expected) {
            // The body keeps what it had.
        }
        NativePhysics.removeBody(world, body);
        NativePhysics.setEnvironment(world, new double[] {0, 0, -9.81, 0, 0, 0, 1.225, 0, 0, 1_000});
    }

    /** The same combined JAR must expose the docking JNI on every verified platform. */
    private static void checkDocking(long world) {
        NativePhysics.setEnvironment(world, new double[10]);
        double[] pose = {0, 100, 0, 0, 0, 0, 1, 0.25, 0, 0, 0, 0, 0};
        double[] box = {0, 0, 0, .5, .5, .5, .65, 0};
        double[] mass = {0, 0, 0, .5, .5, .5, 500};
        double[] empty = {};
        long first = NativePhysics.addBody(world, pose, box, empty, mass, empty);
        pose[0] = 20;
        long second = NativePhysics.addBody(world, pose, box, empty, mass, empty);
        NativePhysics.step(world, 0, 0, 0);
        double[] before = NativePhysics.dockingState(world, first, second);
        if (before.length != 32) throw new AssertionError("Wrong length for the native docking state");
        long link = NativePhysics.addDock(world, first, second, (before[0] + before[16]) * 0.5, 100, 0);
        if (link == 0 || !java.util.Arrays.equals(before, NativePhysics.dockingState(world, first, second))) {
            throw new AssertionError("Native docking capture unexpectedly changed the pose");
        }
        NativePhysics.setLinearVelocity(world, first, 1.25, 0, 0);
        for (int step = 0; step < 10; step++) NativePhysics.step(world, 0, 0, 0);
        double[] linked = NativePhysics.dockingState(world, first, second);
        if (Math.abs(linked[7] - 0.75) > 1e-5 || Math.abs(linked[23] - 0.75) > 1e-5
                || Math.abs(linked[16] - linked[0] - 20) > 1e-5) {
            throw new AssertionError("Native docking did not couple equal masses");
        }
        NativePhysics.removeDock(world, link);
        NativePhysics.setLinearVelocity(world, first, 1.5, 0, 0);
        NativePhysics.step(world, 0, 0, 0);
        double[] detached = NativePhysics.dockingState(world, first, second);
        if (Math.abs(detached[7] - 1.5) > 1e-5 || Math.abs(detached[23] - 0.75) > 1e-5) {
            throw new AssertionError("Removing the native docking link did not separate the bodies");
        }
        NativePhysics.removeBody(world, first);
        NativePhysics.removeBody(world, second);
        NativePhysics.setEnvironment(world, new double[] {0, 0, -9.81, 0, 0, 0, 1.225, 0, 0, 1_000});
    }

    private static void checkGas() {
        var domain = new dev.aerolith.gas.GasDomain(16);
        domain.place(0, 0, 0);
        try (var grid = domain.grid) {
            grid.setAmbient(1.225f);
            grid.setSolid(8, 4, 8, true);
            for (int i = 0; i < 6; i++) {
                grid.inject(8, 8, 8, 120, 0, -50, 0, 2000, 1, 0.05);
                grid.step(0.05f);
            }
            float peak = grid.peakGaugePressureLastStep();
            float h6 = grid.heat(8, 6, 8);
            float h7 = grid.heat(8, 7, 8);
            float h8 = grid.heat(8, 8, 8);
            if (!(peak > 0) || !(Math.max(h6, Math.max(h7, h8)) > 10)) {
                throw new AssertionError("The native gas solver did not produce expected plume/pressure: peak="
                        + peak + " h6=" + h6 + " h7=" + h7 + " h8=" + h8);
            }
            domain.sprayWater(8.5, 8.5, 8.5, 0, -1, 0, 12, 0.15, 3);
            grid.step(0.05f);
            if (!(grid.steamKgPerSecond() > 0)) throw new AssertionError("The packaged gas solver did not evaporate water");
        }
    }

    private static void checkCapacity(long world) {
        double[] pose = {0, 20, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0};
        double[] box = {0, 0, 0, 0.5, 0.5, 0.5, 0.65, 0}, mass = {0, 0, 0, 0.5, 0.5, 0.5, 500}, empty = {};
        long last = 0;
        for (int i = 0; i < WorldPhysics.MAX_BODIES; i++) {
            pose[0] = 2 * i;
            last = NativePhysics.addBody(world, pose, box, empty, mass, empty);
        }
        double[] moved = NativePhysics.step(world, 0, 0, 0);
        if (moved.length != WorldPhysics.MAX_BODIES * NativePhysics.RECORD) throw new AssertionError("Not all bodies stepped");
        try {
            NativePhysics.addBody(world, pose, box, empty, mass, empty);
            throw new AssertionError("Java and native body limits differ");
        } catch (IllegalStateException expected) {
            if (!"world body limit reached".equals(expected.getMessage())) throw expected;
        }
        NativePhysics.removeBody(world, last);
        NativePhysics.addBody(world, pose, box, empty, mass, empty);
    }
}
