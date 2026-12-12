package dev.aerolith;

import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.AerolithEvents;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.FlightEnvironment;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;

final class CraftStagingGameTests {
    private static final BlockPos A = BlockPos.ZERO, B = A.east(), C = B.east(), D = C.east();
    private CraftStagingGameTests() {}

    private static CraftHandle craft(GameTestHelper test, double x) {
        return AerolithApi.createFromBlocks(test.getLevel(), Map.of(
                A, Blocks.IRON_BLOCK.defaultBlockState(), B, Blocks.IRON_BLOCK.defaultBlockState(),
                C, Blocks.IRON_BLOCK.defaultBlockState(), D, Blocks.CHEST.defaultBlockState()),
                new Vec3(x, 2_500, -140_000), null).orElseThrow();
    }

    private static ChestBlockEntity chest(CraftHandle craft) {
        return (ChestBlockEntity) craft.entity().plotLevel().getBlockEntity(craft.entity().plotPos(D));
    }

    private static Vec3 pointVelocity(CraftHandle craft, Vec3 point) {
        return craft.linearVelocity().add(craft.angularVelocity().cross(point.subtract(craft.centerOfMass())));
    }

    static void motionAndCargo(GameTestHelper test) {
        var level = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        CraftHandle original = craft(test, -139_800);
        chest(original).setItem(4, new ItemStack(Items.DIAMOND, 7));
        test.assertTrue(original.setAdditionalMass(C, 500.0), "Cannot put ballast in the fragment");
        test.assertTrue(original.applyImpulseAt(new Vec3(3_000, 20_000, 4_000), original.localToWorld(new Vec3(-0.15, 0, 0.4))),
                "Cannot start rotation");
        test.startSequence().thenIdle(5).thenExecute(() -> {
            WorldPhysics.of(level).finishPoseBeforeHullEdit();
            test.assertTrue(original.spin() > 0.01, "Parent is not spinning");
            Vec3 atA = original.localToWorld(Vec3.atLowerCornerOf(A));
            Vec3 atC = original.localToWorld(Vec3.atLowerCornerOf(C));
            Vec3 va = pointVelocity(original, atA);
            Vec3 vc = pointVelocity(original, atC);
            Vec3 spin = original.angularVelocity();
            double mass = original.mass();
            int originalId = original.id();
            CraftHandle fragment = AerolithApi.stage(original, Set.of(C, D), null).orElseThrow();
            try {
                test.assertTrue(original.id() == originalId && fragment.id() != originalId, "Wrong handles");
                test.assertTrue(original.entity().cells().keySet().equals(Set.of(A, B)), "Wrong parent cells");
                test.assertTrue(fragment.entity().cells().keySet().equals(Set.of(C, D)), "Wrong fragment cells");
                test.assertTrue(fragment.additionalMass(C) == 500.0 && original.additionalMass() == 0.0, "Incorrect ballast split");
                test.assertTrue(Math.abs(original.mass() + fragment.mass() - mass) < 1.0e-8, "Mass not conserved");
                test.assertTrue(chest(fragment).getItem(4).is(Items.DIAMOND) && chest(fragment).getItem(4).getCount() == 7, "Cargo changed");
                test.assertTrue(original.entity().plotLevel().getBlockEntity(original.entity().plotPos(D)) == null, "Cargo duplicated");
                test.assertTrue(atA.distanceTo(original.localToWorld(Vec3.atLowerCornerOf(A))) < 1.0e-9, "Parent teleported");
                test.assertTrue(atC.distanceTo(fragment.localToWorld(Vec3.atLowerCornerOf(C))) < 1.0e-9, "Fragment teleported");
                test.assertTrue(va.distanceTo(pointVelocity(original, atA)) < 1.0e-8, "Parent point velocity changed");
                test.assertTrue(vc.distanceTo(pointVelocity(fragment, atC)) < 1.0e-8, "Fragment point velocity changed");
                test.assertTrue(original.angularVelocity().equals(spin) && fragment.angularVelocity().equals(spin), "Rotation not inherited");
            } finally {
                original.entity().discard();
                fragment.entity().discard();
                AerolithApi.setFlightEnvironment(level, previous);
            }
        }).thenSucceed();
    }

    static void immediateVelocity(GameTestHelper test) {
        CraftHandle original = craft(test, -139_400);
        CraftHandle fragment = null;
        try {
            Vec3 requested = new Vec3(4, 2, -3);
            test.assertTrue(original.setLinearVelocity(requested), "Could not set native velocity");
            // Do not advance the server or publish a pose between the velocity write and the split.
            fragment = AerolithApi.stage(original, Set.of(C, D), null).orElseThrow();
            test.assertTrue(original.linearVelocity().distanceTo(requested) < 1.0e-9, "Parent lost the just-issued velocity");
            test.assertTrue(fragment.linearVelocity().distanceTo(requested) < 1.0e-9, "Fragment lost the just-issued velocity");
        } finally {
            original.entity().discard();
            if (fragment != null) fragment.entity().discard();
        }
        test.succeed();
    }

    static void refusal(GameTestHelper test) {
        var level = test.getLevel();
        CraftHandle original = craft(test, -139_600);
        chest(original).setItem(9, new ItemStack(Items.GOLD_INGOT, 3));
        Consumer<AerolithEvents.CraftStageEvent> veto = event -> {
            if (event.parent().entity() == original.entity()) event.setCanceled(true);
        };
        Consumer<EntityJoinLevelEvent> refuseChild = event -> {
            if (event.getLevel() == level && event.getEntity() instanceof CraftEntity child
                    && child != original.entity() && child.position().equals(original.entity().position())) event.setCanceled(true);
        };
        try {
            test.assertTrue(AerolithApi.stage(original, Set.of(A, C), null).isEmpty(), "Allowed disconnected partition");
            test.assertTrue(AerolithApi.stage(original, Set.of(B, C, D.east()), null).isEmpty(), "Allowed a nonexistent cell");
            NeoForge.EVENT_BUS.addListener(veto);
            test.assertTrue(AerolithApi.stage(original, Set.of(C, D), null).isEmpty(), "Protection veto ignored");
            NeoForge.EVENT_BUS.unregister(veto);
            NeoForge.EVENT_BUS.addListener(refuseChild);
            test.assertTrue(AerolithApi.stage(original, Set.of(C, D), null).isEmpty(), "Entity join veto ignored");
            test.assertTrue(original.entity().cells().keySet().equals(Set.of(A, B, C, D)), "Veto changed original cells");
            test.assertTrue(chest(original).getItem(9).is(Items.GOLD_INGOT) && chest(original).getItem(9).getCount() == 3,
                    "Veto lost inventory");
        } finally {
            NeoForge.EVENT_BUS.unregister(veto);
            NeoForge.EVENT_BUS.unregister(refuseChild);
            original.entity().discard();
        }
        test.succeed();
    }
}
