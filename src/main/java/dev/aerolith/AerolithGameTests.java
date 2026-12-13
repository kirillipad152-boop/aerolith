package dev.aerolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.FenceGateBlock;
import net.minecraft.world.level.block.LeverBlock;
import net.minecraft.world.level.block.RotatedPillarBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.level.block.state.properties.WallSide;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;

public final class AerolithGameTests {
    private static CompoundTag save(CraftEntity craft) {
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, craft.registryAccess());
        craft.saveWithoutId(output);
        return output.buildResult();
    }

    private static void load(CraftEntity craft, CompoundTag tag) {
        craft.load(TagValueInput.create(ProblemReporter.DISCARDING, craft.registryAccess(), tag));
    }

    public static void assembleLandSaveAndDock(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        ServerPlayer player = editor(level);
        for (int z = 1; z <= 8; z++) {
            for (int x = 1; x <= 8; x++) test.setBlock(x, 1, z, Blocks.SMOOTH_STONE_SLAB);
        }
        BlockPos low = new BlockPos(4, 6, 4);
        BlockPos high = low.above();
        BlockState log = Blocks.OAK_LOG.defaultBlockState().setValue(RotatedPillarBlock.AXIS, Direction.Axis.X);
        test.setBlock(low, log);
        test.setBlock(high, Blocks.WOOL.pick(net.minecraft.world.item.DyeColor.RED));
        CraftEntity craft = assembleWithTool(test, player, low, high);
        test.assertBlockPresent(Blocks.AIR, low);
        test.assertBlockPresent(Blocks.AIR, high);
        BlockPos floorAt = test.absolutePos(new BlockPos(4, 1, 4));
        double floorTop = floorAt.getY() + 0.5;

        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(Math.abs(craft.getY() - (floorTop + 0.5)) < 0.08,
                    "Hull did not rest on the half-height slab: y=" + craft.getY() + ", expected=" + (floorTop + 0.5)
                            + ", speed=" + craft.speed() + ", simulated=" + WorldPhysics.of(level).isSimulated(craft)
                            + ", actual bounds=" + craft.getBoundingBox() + ", floor=" + floorAt
                            + ", " + level.getBlockState(floorAt)
                            + ", slab shape=" + level.getBlockState(floorAt).getCollisionShape(level, floorAt).toAabbs()
                            + ", hull=" + craft.hull().localBounds + ", rotation=" + craft.orientation(1));
            test.assertTrue(craft.speed() < 0.25 && craft.spin() < 0.3, "Hull did not settle");
        }).thenExecute(() -> {
            CompoundTag saved = save(craft);
            CraftEntity restored = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
            test.assertTrue(restored != null, "Cannot recreate a hull");
            load(restored, saved);
            test.assertTrue(java.util.Set.copyOf(restored.blocks()).equals(java.util.Set.copyOf(craft.blocks())) && restored.canEdit(player)
                    && restored.position().distanceToSqr(craft.position()) < 0.000001, "Hull state was not saved losslessly");

            BlockPos dock = StructureTransfer.dockingAnchor(craft);
            level.setBlockAndUpdate(dock.above(), Blocks.DIAMOND_BLOCK.defaultBlockState());
            test.assertTrue(!StructureTransfer.dock(level, player, craft) && !craft.isRemoved(), "Dock wrote through an obstruction");
            test.assertTrue(level.getBlockState(dock.above()).is(Blocks.DIAMOND_BLOCK), "An existing block was overwritten");
            level.setBlockAndUpdate(dock.above(), Blocks.AIR.defaultBlockState());
            test.assertTrue(StructureTransfer.dock(level, player, craft) && craft.isRemoved(),
                    "Stopped hull did not dock at " + dock + " with reference y=" + craft.getY()
                            + ", speed=" + craft.speed() + ", spin=" + craft.spin());
            test.assertTrue(level.getBlockState(dock) == log && level.getBlockState(dock.above()).is(Blocks.WOOL.pick(net.minecraft.world.item.DyeColor.RED)),
                    "Docking did not preserve exact blocks and state");
        }).thenSucceed();
    }

    public static void storageKeepsItsItemsThroughAssemblingAndDocking(GameTestHelper test) {
        test.assertTrue(test.getLevel().getServer().getRecipeManager().byKey(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.RECIPE, Identifier.fromNamespaceAndPath(Aerolith.ID, "assembler"))).isPresent(),
                "The survival crafting recipe is missing");
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        BlockPos p = new BlockPos(4, 4, 4);
        test.setBlock(p, Blocks.OAK_PLANKS);
        test.setBlock(p.above(), Blocks.CHEST);
        var chest = (net.minecraft.world.level.block.entity.ChestBlockEntity) level.getBlockEntity(test.absolutePos(p.above()));
        chest.setItem(3, new ItemStack(Items.DIAMOND, 5));
        CraftEntity craft = assembleWithTool(test, player, p, p.above());
        test.assertBlockPresent(Blocks.AIR, p.above());
        var plot = craft.plotLevel();
        var inPlot = plot.getBlockEntity(craft.plotPos(BlockPos.ZERO.above()));
        test.assertTrue(inPlot instanceof net.minecraft.world.level.block.entity.ChestBlockEntity stored && stored.getItem(3).is(Items.DIAMOND)
                && stored.getItem(3).getCount() == 5, "The chest did not keep its items in the plot");
        test.assertTrue(level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, new net.minecraft.world.phys.AABB(test.absolutePos(p)).inflate(6)).isEmpty(),
                "Assembling a chest must not spill what is in it");
        test.assertTrue(StructureTransfer.dock(level, player, craft), "The craft with a chest did not dock");
        var restored = (net.minecraft.world.level.block.entity.ChestBlockEntity) level.getBlockEntity(craft.blockPosition().above());
        BlockPos dockAt = StructureTransfer.dockingAnchor(craft);
        var back = (net.minecraft.world.level.block.entity.ChestBlockEntity) level.getBlockEntity(dockAt.above());
        test.assertTrue(back != null && back.getItem(3).is(Items.DIAMOND) && back.getItem(3).getCount() == 5,
                "The chest did not get its items back when the craft docked");
        test.succeed();
    }

    public static void partialHullVolumeGeometryAndMaterials(GameTestHelper test) {
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        BlockPos slabPos = new BlockPos(4, 4, 4);
        BlockState bottom = Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.BOTTOM);
        BlockState top = bottom.setValue(SlabBlock.TYPE, SlabType.TOP);
        var pair = new Hull(List.of(new CraftBlock(BlockPos.ZERO, bottom), new CraftBlock(BlockPos.ZERO.east(), bottom)));
        var split = new Hull(List.of(new CraftBlock(BlockPos.ZERO, bottom), new CraftBlock(BlockPos.ZERO.east(), top)));
        test.assertTrue(Math.abs(surfaceArea(pair) - 7.0) < 1e-7 && Math.abs(surfaceArea(split) - 8.0) < 1e-7,
                "Only physically covered faces should be removed from aerodynamic area");
        BlockState stair = Blocks.OAK_STAIRS.defaultBlockState();
        test.setBlock(slabPos, bottom);
        test.setBlock(slabPos.east(), stair);
        CraftEntity craft = assembleWithTool(test, player, slabPos, slabPos.east());
        test.assertTrue(Math.abs(craft.hull().mass - 600.0) < 1e-7 && craft.collisionBoxes().size() == 3,
                "A half slab and a 3/4 stair must use their real volume and boxes");
        test.assertTrue(craft.hull().localCom.x > 0.5 && craft.hull().localCom.y < -0.1,
                "Half-height shapes must affect COM");
        var coefficients = new FrictionConfig(List.of("minecraft:oak_slab=0.1", " minecraft:oak_slab = 0.27 ",
                "minecraft:oak_stairs=0.4", "minecraft:oak_stairs=NaN"));
        var packed = craft.hull().colliders(coefficients);
        test.assertTrue(packed.boxes().length == 2 * Hull.COLLIDER
                && java.util.Arrays.equals(packed.frictionCells(), new double[] {0.27, 0.4}), "The merged slab/stair box lost its per-block friction");
        test.assertTrue(StructureTransfer.dock(level, player, craft), "Partial hull failed to dock");
        test.assertTrue(level.getBlockState(test.absolutePos(slabPos)) == bottom
                && level.getBlockState(test.absolutePos(slabPos.east())) == stair, "Partial block state was not retained");
        test.succeed();
    }

    private static double surfaceArea(Hull hull) {
        double sum = 0.0;
        for (int i = 0; i < hull.surfaces.length; i += 8) if (hull.surfaces[i] == 0) sum += hull.surfaces[i + 7];
        return sum;
    }

    public static void commonMaterialsHaveDensity(GameTestHelper test) {
        var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
        int solid = 0, known = 0;
        for (var block : registry) {
            BlockState state = block.defaultBlockState();
            if (!registry.getKey(block).getNamespace().equals("minecraft") || !Materials.hasCollision(state)) continue;
            solid++;
            if (Materials.density(state) > 0) known++;
        }
        test.assertTrue(known * 10 >= solid * 9, "Density should cover 90% of vanilla collision blocks: " + known + "/" + solid);
        Aerolith.LOG.info("Material density coverage (collidable vanilla defaults): {}/{}", known, solid);
        test.assertTrue(Materials.massDensity(Blocks.OAK_FENCE.defaultBlockState()) == Materials.massDensity(Blocks.OAK_PLANKS.defaultBlockState())
                && Materials.massDensity(Blocks.SPRUCE_FENCE.defaultBlockState()) == Materials.massDensity(Blocks.SPRUCE_PLANKS.defaultBlockState())
                && Materials.massDensity(Blocks.GLASS_PANE.defaultBlockState()) == Materials.massDensity(Blocks.GLASS.defaultBlockState())
                && Materials.massDensity(Blocks.DIAMOND_BLOCK.defaultBlockState()) > Materials.massDensity(Blocks.STONE.defaultBlockState())
                && Materials.massDensity(Blocks.STONE.defaultBlockState()) > Materials.massDensity(Blocks.SAND.defaultBlockState()),
                "Common materials or variants have inconsistent densities");
        test.succeed();
    }

    public static void fencesReconnectWhenAssembledAndDocked(GameTestHelper test) {
        ServerPlayer player = editor(test.getLevel());
        BlockPos left = new BlockPos(4, 4, 5), middle = left.east(), right = middle.east();
        BlockState fence = Blocks.OAK_FENCE.defaultBlockState();
        test.setBlock(left, fence.setValue(FenceBlock.EAST, true));
        test.setBlock(middle, fence.setValue(FenceBlock.WEST, true).setValue(FenceBlock.EAST, true));
        test.setBlock(right, fence.setValue(FenceBlock.WEST, true));
        test.assertTrue(test.getBlockState(middle).getValue(FenceBlock.EAST), "Test row must start connected");

        CraftEntity craft = assembleWithTool(test, player, left, middle);
        test.assertTrue(craft.cells().get(BlockPos.ZERO).getValue(FenceBlock.EAST), "A connection inside the craft was lost");
        BlockState end = craft.cells().get(BlockPos.ZERO.east());
        test.assertTrue(end.getValue(FenceBlock.WEST) && !end.getValue(FenceBlock.EAST)
                && !test.getBlockState(right).getValue(FenceBlock.WEST), "A connection to the old world survived assembly");
        Vec3 across = new Vec3(0, 0, 1);
        test.assertTrue(craft.hull().pick(new Vec3(0.4, 0, -1), across, 2) != null
                && craft.hull().pick(new Vec3(0.4, 0.15, -1), across, 2) == null, "Fence rails must have the visible gap between them");

        var saved = save(craft);
        ServerLevel plot = craft.plotLevel();
        BlockPos oldEnd = craft.plotPos(BlockPos.ZERO.east());
        craft.remove(net.minecraft.world.entity.Entity.RemovalReason.UNLOADED_TO_CHUNK);
        plot.setBlock(oldEnd, end.setValue(FenceBlock.EAST, true), Plots.QUIET);
        var level = test.getLevel();
        craft = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        load(craft, saved);
        test.assertTrue(level.addFreshEntity(craft), "Could not reload the saved fence craft");
        craft.settle();
        test.assertFalse(craft.cells().get(BlockPos.ZERO.east()).getValue(FenceBlock.EAST), "An older saved plot kept its stale fence rail");
        test.assertTrue(StructureTransfer.dock(test.getLevel(), player, craft), "Fence craft would not dock");
        test.assertTrue(test.getBlockState(middle).getValue(FenceBlock.EAST) && test.getBlockState(right).getValue(FenceBlock.WEST),
                "Docked and existing fences did not reconnect to each other");
        test.succeed();
    }

    public static void stoneWallsUseLowArmsOffTheWorldAndReconnectOnDocking(GameTestHelper test) {
        ServerPlayer player = editor(test.getLevel());
        BlockPos left = new BlockPos(4, 4, 5), middle = left.east(), right = middle.east();
        BlockState wall = Blocks.COBBLESTONE_WALL.defaultBlockState();
        test.setBlock(left, wall.setValue(WallBlock.EAST, WallSide.LOW));
        test.setBlock(right, wall.setValue(WallBlock.WEST, WallSide.LOW));
        test.setBlock(middle, Blocks.STONE_BRICK_WALL.defaultBlockState()
                .setValue(WallBlock.WEST, WallSide.LOW).setValue(WallBlock.EAST, WallSide.LOW));
        test.setBlock(middle.above(), Blocks.STONE);
        test.assertTrue(test.getBlockState(middle).getValue(WallBlock.WEST) == WallSide.TALL, "Stone above the wall must raise its arms");

        CraftEntity craft = assembleWithTool(test, player, left, middle);
        var state = craft.cells().get(BlockPos.ZERO.east());
        test.assertTrue(state.getValue(WallBlock.WEST) == WallSide.LOW && state.getValue(WallBlock.EAST) == WallSide.NONE
                && state.getValue(WallBlock.UP) && test.getBlockState(right).getValue(WallBlock.WEST) == WallSide.NONE,
                "The stone wall must recalculate its post and arms using only its new neighbours");
        Vec3 across = new Vec3(0, 0, 1);
        test.assertTrue(craft.hull().pick(new Vec3(0.6, 0.25, -1), across, 2) != null
                && craft.hull().pick(new Vec3(0.6, 0.42, -1), across, 2) == null
                && craft.collisionBoxes().stream().anyMatch(box -> box.maxY == 1.0 && box.minX <= 0.6 && box.maxX >= 0.6),
                "The low arm must use its visible shape for aiming and keep the vanilla entity barrier");
        test.assertTrue(StructureTransfer.dock(test.getLevel(), player, craft), "Stone walls would not dock");
        state = test.getBlockState(middle);
        test.assertTrue(state.getValue(WallBlock.WEST) == WallSide.TALL && state.getValue(WallBlock.EAST) == WallSide.TALL
                && test.getBlockState(right).getValue(WallBlock.WEST) == WallSide.LOW,
                "Docked stone walls must reconnect to world walls and recover their tall arms");
        test.succeed();
    }

    public static void faceAdjacentCellsStayOneCraftWithoutShapeContact(GameTestHelper test) {
        BlockPos bottom = new BlockPos(5, 6, 5);
        ServerPlayer player = editor(test.getLevel());
        test.setBlock(bottom, Blocks.SMOOTH_STONE_SLAB);
        CraftEntity craft = assembleWithTool(test, player, bottom, bottom);
        Vec3 eye = craft.position().add(0, 2.5, 0);
        player.setPos(eye.x, eye.y - player.getEyeHeight(), eye.z);
        player.setXRot(90);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.COBBLESTONE_SLAB, 3));
        craft.interact(player, InteractionHand.MAIN_HAND);

        BlockState upper = craft.cells().get(BlockPos.ZERO.above());
        test.assertTrue(craft.blocks().size() == 2 && upper != null && upper.is(Blocks.COBBLESTONE_SLAB)
                && upper.getValue(SlabBlock.TYPE) == SlabType.BOTTOM, "A placed slab in a face-adjacent cell must stay on the same craft");
        test.assertTrue(craft.collisionBoxes().stream().noneMatch(box -> box.minY < 0.25 && box.maxY > 0.25),
                "Connecting the cells must not fill the half-block air gap between the slab shapes");
        test.assertTrue(StructureTransfer.dock(test.getLevel(), player, craft), "Could not dock the two-slab craft");
        craft = assembleWithTool(test, player, bottom, bottom.above());
        test.assertTrue(craft.blocks().size() == 2, "Assembly must use the same face-adjacency rule as editing");
        craft.discard();
        test.succeed();
    }

    public static void blocksMeetingAtAnEdgeStayOneCraft(GameTestHelper test) {
        floor(test);
        ServerPlayer player = editor(test.getLevel());
        test.setBlock(4, 2, 4, Blocks.OAK_PLANKS);
        test.setBlock(5, 2, 5, Blocks.OBSIDIAN);
        CraftEntity diagonal = assembleWithTool(test, player, new BlockPos(4, 2, 4), new BlockPos(5, 2, 5));
        test.assertTrue(diagonal.blocks().size() == 2, "Two blocks that meet along an edge must assemble into one craft");
        diagonal.discard();

        test.setBlock(4, 2, 4, Blocks.OAK_PLANKS);
        test.setBlock(5, 2, 4, Blocks.OAK_PLANKS);
        test.setBlock(5, 2, 5, Blocks.OAK_PLANKS);
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(4, 2, 4), new BlockPos(5, 2, 5));
        var corner = craft.blocks().stream().filter(b -> b.offset().equals(BlockPos.ZERO.east())).findFirst().orElseThrow();
        CraftEditing.remove(craft, List.of(corner));
        var parts = test.getLevel().getEntities(Aerolith.CRAFT.get(), craft.getBoundingBox().inflate(8), c -> true);
        test.assertTrue(parts.size() == 1 && parts.getFirst().blocks().size() == 2,
                "Breaking the corner of an L must leave the diagonal blocks as one craft, got " + parts.size() + " crafts");
        parts.forEach(CraftEntity::discard);
        test.succeed();
    }

    public static void openingGateKeepsTheCraftAndItsMass(GameTestHelper test) {
        Vec3 start = Vec3.atCenterOf(test.absolutePos(new BlockPos(5, 6, 5)));
        CraftEntity craft = StructureTransfer.create(test.getLevel(), List.of(new CraftBlock(BlockPos.ZERO,
                Blocks.OAK_FENCE_GATE.defaultBlockState().setValue(FenceGateBlock.IN_WALL, true))), start, UUID.randomUUID());
        test.assertTrue(craft != null && !craft.collisionBoxes().isEmpty(), "Closed gate must block movement");
        BlockPos gate = craft.plotOrigin();
        ServerLevel plot = craft.plotLevel();
        BlockState state = plot.getBlockState(gate);
        test.assertFalse(state.getValue(FenceGateBlock.IN_WALL), "Gate kept a wall connection after being moved away");
        double mass = craft.hull().mass;
        plot.setBlockAndUpdate(gate, state.setValue(FenceGateBlock.OPEN, true));
        craft.settle();
        test.assertTrue(!craft.isRemoved() && Math.abs(craft.hull().mass - mass) < 1e-9
                && craft.collisionBoxes().isEmpty(), "An open gate must be passable but keep its mass and craft");
        Vec3 ray = new Vec3(0, 0, -2);
        test.assertTrue(craft.hull().pick(ray, new Vec3(0, 0, 1), 4) == null, "An open doorway must not have a rigid panel in its middle");
        craft.discard();
        test.succeed();
    }

    public static void craftLandsAtVisibleFenceHeight(GameTestHelper test) {
        BlockPos pos = new BlockPos(5, 3, 5);
        test.setBlock(pos, Blocks.OAK_FENCE);
        Vec3 fence = Vec3.atCenterOf(test.absolutePos(pos));
        CraftEntity craft = StructureTransfer.create(test.getLevel(), List.of(new CraftBlock(BlockPos.ZERO,
                Blocks.OAK_PLANKS.defaultBlockState())), fence.add(0, 3, 0), UUID.randomUUID());
        test.assertTrue(craft != null, "Could not spawn craft over the fence");
        test.startSequence().thenWaitUntil(() ->
                test.assertTrue(Math.abs(craft.getY() - (fence.y + 1)) < 0.04 && craft.speed() < 0.1,
                        "Rigid craft must rest on the post, not the invisible player barrier: y=" + craft.getY())
        ).thenExecute(craft::discard).thenSucceed();
    }

    public static void itemRestsOnSolidDeck(GameTestHelper test) {
        CraftEntity craft = plankSquare(test, false);
        var item = test.spawnItem(Items.STICK, 5.5f, 6f, 5.5f);
        test.startSequence().thenWaitUntil(() ->
                test.assertTrue(Math.abs(item.getY() - (craft.getY() + 0.5)) < 0.1 && item.getDeltaMovement().lengthSqr() < 0.01,
                        "Dropped item did not stop on the hull deck, y=" + item.getY() + " deck=" + (craft.getY() + 0.5))
        ).thenExecute(() -> { item.discard(); craft.discard(); }).thenSucceed();
    }

    public static void itemFallsThroughHullGap(GameTestHelper test) {
        CraftEntity craft = plankSquare(test, true);
        var item = test.spawnItem(Items.STICK, 5.5f, 6f, 5.5f);
        double floorTop = craft.getY() - 0.5;
        test.startSequence().thenWaitUntil(() ->
                test.assertTrue(Math.abs(item.getY() - floorTop) < 0.1,
                        "Item was blocked by empty space in the hull, y=" + item.getY() + " floor=" + floorTop)
        ).thenExecute(() -> { item.discard(); craft.discard(); }).thenSucceed();
    }

    public static void brokenMiddleSplitsCraftIntoTwoBodiesWithSameMomentum(GameTestHelper test) {
        floor(test);
        for (int x = 3; x <= 7; x++) test.setBlock(x, 2, 5, Blocks.OAK_PLANKS);
        CraftEntity craft = assembleWithTool(test, editor(test.getLevel()), new BlockPos(3, 2, 5), new BlockPos(7, 2, 5));
        var middle = craft.blocks().stream().filter(b -> b.offset().equals(BlockPos.ZERO)).findFirst().orElseThrow();
        CraftEditing.remove(craft, List.of(middle));
        var parts = test.getLevel().getEntities(Aerolith.CRAFT.get(), craft.getBoundingBox().inflate(8), c -> true);
        test.assertTrue(parts.size() == 2, "Removing the middle block must leave two crafts, got " + parts.size());
        test.assertTrue(parts.stream().mapToInt(c -> c.blocks().size()).sum() == 4, "No block may be lost or duplicated");
        test.assertTrue(parts.stream().allMatch(c -> Hull.connected(c.blocks())), "Each piece must be connected");
        parts.forEach(CraftEntity::discard);
        test.succeed();
    }

    public static void playerPlacesAndBreaksBlocksWithTheCrosshair(GameTestHelper test) {
        floor(test);
        test.setBlock(5, 2, 5, Blocks.OAK_PLANKS);
        ServerPlayer player = editor(test.getLevel());
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(5, 2, 5), new BlockPos(5, 2, 5));
        Vec3 above = craft.position().add(0, 2.5, 0);
        player.setPos(above.x, above.y - player.getEyeHeight(), above.z);
        player.setXRot(90);
        ItemStack stack = new ItemStack(Items.STONE_BRICKS, 3);
        player.setItemInHand(InteractionHand.MAIN_HAND, stack);
        craft.interact(player, InteractionHand.MAIN_HAND);
        test.assertTrue(craft.blocks().size() == 2 && stack.getCount() == 2, "A block item right-clicked on the top face must be placed above");
        test.assertTrue(craft.blocks().stream().anyMatch(b -> b.offset().equals(BlockPos.ZERO.above()) && b.state().is(Blocks.STONE_BRICKS)),
                "The new block must sit in the cell above the hit block");

        player.setPos(player.getX(), player.getY() + 1, player.getZ());
        craft.skipAttackInteraction(player);
        test.assertTrue(craft.blocks().size() == 2, "In survival one punch must not break a block at once");
        test.assertTrue(craft.pendingPushes() > 0, "A punch must push the craft");
        for (int i = 0; i < 4000 && craft.blocks().size() == 2; i++) craft.skipAttackInteraction(player);
        test.assertTrue(craft.blocks().size() == 1 && craft.blocks().getFirst().state().is(Blocks.OAK_PLANKS),
                "Hitting for long enough must remove the nearest block along the ray");
        var items = test.getLevel().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, craft.getBoundingBox().inflate(3));
        test.assertTrue(items.isEmpty(), "Stone bricks mined by hand must not drop, as in vanilla");
        for (int i = 0; i < 4000 && !craft.isRemoved(); i++) craft.skipAttackInteraction(player);
        test.assertTrue(craft.isRemoved(), "Breaking the last block must remove the craft");
        items = test.getLevel().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, craft.getBoundingBox().inflate(3));
        test.assertTrue(!items.isEmpty(), "Planks mined by hand must drop their item in survival");
        items.forEach(net.minecraft.world.entity.Entity::discard);
        craft.discard();
        test.succeed();
    }

    public static void placingAboveAPlotSectionUpdatesTheHullImmediately(GameTestHelper test) {
        var level = test.getLevel();
        var player = editor(level);
        var plank = Blocks.OAK_PLANKS.defaultBlockState();
        var blocks = new ArrayList<CraftBlock>();
        for (int y = 0; y < 16; y++) blocks.add(new CraftBlock(BlockPos.ZERO.above(y), plank));
        Vec3 base = test.absoluteVec(new Vec3(5.5, 30.5, 5.5));
        CraftEntity craft = StructureTransfer.create(level, blocks, base, player.getUUID());
        test.assertTrue(craft != null, "Could not assemble the mast");
        double oldMass = craft.hull().mass;
        Vec3 tip = base.add(0, 16, 0);
        AABB top = AABB.ofSize(tip, 0.8, 0.8, 0.8);
        test.assertTrue(!HullCollisions.overlapsCraft(level, top, null), "Empty space above the mast was blocked");
        player.setPos(tip.add(0, 2 - player.getEyeHeight(), 0));
        player.setXRot(90);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.OAK_PLANKS));
        craft.interact(player, InteractionHand.MAIN_HAND);
        test.assertTrue(craft.cells().get(BlockPos.ZERO.above(16)) == plank && craft.chunkKeys().size() == 1,
                "Extending the mast across a section must not allocate another plot column");
        test.assertTrue(HullCollisions.overlapsCraft(level, top, null) && craft.getBoundingBox().maxY == tip.y + 0.5
                        && Math.abs(craft.hull().mass - oldMass - Materials.massDensity(plank)) < 1.0e-6,
                "The new block did not immediately extend the hitbox, collisions and mass");
        CraftEditing.remove(craft, List.of(new CraftBlock(BlockPos.ZERO.above(16), plank)));
        test.assertTrue(!HullCollisions.overlapsCraft(level, top, null) && Math.abs(craft.hull().mass - oldMass) < 1.0e-6,
                "Removed top block still has physics");
        craft.discard();
        test.succeed();
    }

    public static void fragmentsOfASpinningFallingCraftStayAboveTheFloor(GameTestHelper test) {
        // Spinning pieces fly several blocks sideways, so the floor is wide; the test area is capped by barriers at 12.
        for (int x = -15; x <= 25; x++) {
            for (int z = -15; z <= 25; z++) test.setBlock(x, 1, z, Blocks.STONE);
        }
        for (int x = 3; x <= 7; x++) test.setBlock(x, 10, 5, Blocks.WOOL.pick(net.minecraft.world.item.DyeColor.WHITE));
        ServerPlayer owner = editor(test.getLevel());
        CraftEntity craft = assembleWithTool(test, owner, new BlockPos(3, 10, 5), new BlockPos(7, 10, 5));
        WorldPhysics physics = WorldPhysics.of(test.getLevel());
        physics.impulseAt(craft, new Vec3(0, 0, 400), craft.position().add(2, 0, 0));
        double floorTop = test.absolutePos(new BlockPos(0, 2, 0)).getY();
        test.runAfterDelay(6, () -> {
            var middle = craft.blocks().stream().filter(b -> b.offset().equals(BlockPos.ZERO)).findFirst().orElseThrow();
            CraftEditing.remove(craft, List.of(middle));
        });
        test.startSequence().thenIdle(120).thenExecute(() -> {
            // Only this test's pieces: other tests leave crafts lying on the ground below the test floor.
            var parts = test.getLevel().getEntities(Aerolith.CRAFT.get(), craft.getBoundingBox().inflate(40),
                    c -> owner.getUUID().equals(c.ownerId()));
            test.assertTrue(parts.size() == 2, "Expected two pieces, got " + parts.size());
            for (CraftEntity part : parts) {
                test.assertTrue(part.getBoundingBox().minY > floorTop - 0.1,
                        "A fallen piece sank into the floor: minY=" + part.getBoundingBox().minY + " floor=" + floorTop);
            }
            parts.forEach(CraftEntity::discard);
        }).thenSucceed();
    }

    public static void uniformBlocksMergeIntoFewCollidersWithTheSameMass(GameTestHelper test) {
        var planks = Blocks.OAK_PLANKS.defaultBlockState();
        var stone = Blocks.STONE.defaultBlockState();
        var settings = new FrictionConfig(List.of());
        var slab = new java.util.ArrayList<CraftBlock>();
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) slab.add(new CraftBlock(new BlockPos(x, 0, z), planks));
        }
        Hull flat = new Hull(slab);
        var uniform = flat.colliders(settings);
        double[] merged = uniform.boxes();
        test.assertTrue(merged.length == Hull.COLLIDER && merged[3] == 1.5 && merged[4] == 0.5 && merged[5] == 1.5,
                "A 3x1x3 slab of one material must be a single box, got " + merged.length / Hull.COLLIDER);
        test.assertTrue(uniform.frictionCells().length == 0, "A uniform box needs no lookup table");

        var mixed = new java.util.ArrayList<>(slab);
        mixed.set(4, new CraftBlock(BlockPos.ZERO, stone));
        var geometry = new Hull(mixed).colliders(settings);
        double wood = settings.contact(planks).mu(), rock = settings.contact(stone).mu();
        test.assertTrue(geometry.boxes().length == Hull.COLLIDER && geometry.boxes()[6] == Hull.MIXED
                && java.util.Arrays.equals(geometry.frictionCells(), new double[] {wood, wood, wood, wood, rock, wood, wood, wood, wood}),
                "A stone among planks must keep its friction at the middle of the same collider");
        var springy = new java.util.ArrayList<>(slab);
        springy.set(4, new CraftBlock(BlockPos.ZERO, Blocks.SLIME_BLOCK.defaultBlockState()));
        test.assertTrue(new Hull(springy).colliders(settings).boxes().length / Hull.COLLIDER == 1 + 4,
                "Slime in the middle must stay separate: the ring around it needs four boxes");

        double volumeMass = 0;
        double[] masses = new Hull(mixed).masses();
        for (int i = 0; i < masses.length; i += 7) volumeMass += 8 * masses[i + 3] * masses[i + 4] * masses[i + 5] * masses[i + 6];
        test.assertTrue(Math.abs(volumeMass - new Hull(mixed).mass) < 1e-6, "Merging must not change the mass");
        test.succeed();
    }

    public static void serverAcceptsTheClientsBlockChoiceWhenItsOwnRayMisses(GameTestHelper test) {
        floor(test);
        test.setBlock(5, 2, 5, Blocks.OAK_PLANKS);
        ServerPlayer player = editor(test.getLevel());
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(5, 2, 5), new BlockPos(5, 2, 5));
        Vec3 spot = craft.position().add(2, 1, 0);
        player.setPos(spot.x, spot.y - player.getEyeHeight(), spot.z);
        player.setXRot(-60); // looking up and away: the server's own ray finds nothing
        test.assertTrue(CraftEditing.nearest(test.getLevel(), player.getEyePosition(), player.getViewVector(1f), 4.5, 1f) == null,
                "The test needs a view that misses the craft");
        var top = new CraftClick(false, false, false, craft.getId(), BlockPos.ZERO, Direction.UP, new Vec3(0, 0.5, 0));
        var claimed = CraftClick.claimed(player, top, player.blockInteractionRange());
        test.assertTrue(claimed != null && claimed.craft() == craft, "A block in reach must be accepted from the client");
        test.assertTrue(CraftClick.claimed(player, new CraftClick(false, false, false, craft.getId(), BlockPos.ZERO.east(), Direction.UP,
                new Vec3(1, 0.5, 0)), 4.5) == null, "A block that is not part of the craft must be refused");
        test.assertTrue(CraftClick.claimed(player, new CraftClick(false, false, false, craft.getId(), BlockPos.ZERO, Direction.UP,
                new Vec3(40, 0.5, 0)), 4.5) == null, "A hit point far out of reach must be refused");
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.STONE_BRICKS, 2));
        craft.interact(player, InteractionHand.MAIN_HAND, claimed.target());
        test.assertTrue(craft.blocks().size() == 2 && craft.blocks().stream().anyMatch(b -> b.offset().equals(BlockPos.ZERO.above())),
                "The client's choice must decide where the block goes");
        craft.discard();
        test.succeed();
    }

    public static void creativePlayersBreakABlockWithOneHit(GameTestHelper test) {
        floor(test);
        test.setBlock(5, 2, 5, Blocks.OAK_PLANKS);
        test.setBlock(6, 2, 5, Blocks.OAK_PLANKS);
        ServerPlayer player = editor(test.getLevel());
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(5, 2, 5), new BlockPos(6, 2, 5));
        player.setGameMode(net.minecraft.world.level.GameType.CREATIVE);
        Vec3 above = craft.position().add(0.5, 2.5, 0);
        player.setPos(above.x, above.y - player.getEyeHeight(), above.z);
        player.setXRot(90);
        int before = craft.blocks().size();
        craft.skipAttackInteraction(player);
        test.assertTrue(craft.blocks().size() == before - 1, "Creative must break the block in one hit");
        test.assertTrue(test.getLevel().getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
                craft.getBoundingBox().inflate(3)).isEmpty(), "Creative breaking must not drop items");
        test.getLevel().getEntities(Aerolith.CRAFT.get(), craft.getBoundingBox().inflate(10), c -> player.getUUID().equals(c.ownerId()))
                .forEach(CraftEntity::discard);
        test.succeed();
    }

    public static void theFarEndOfALongCraftCanBeAimedAt(GameTestHelper test) {
        // Vanilla entity queries only look two blocks past a section holding the entity's origin, so the ends of a long
        // craft used to be unreachable.
        for (int x = -10; x < 30; x++) test.getLevel().setBlock(test.absolutePos(new BlockPos(x, 2, 5)), Blocks.OAK_PLANKS.defaultBlockState(), 3);
        ServerPlayer player = editor(test.getLevel());
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Aerolith.ASSEMBLER.get()));
        player.setShiftKeyDown(false);
        useTool(player, test.absolutePos(new BlockPos(-10, 2, 5)));
        player.setShiftKeyDown(true);
        useTool(player, test.absolutePos(new BlockPos(29, 2, 5)));
        CraftEntity craft = HullCollisions.crafts(test.getLevel()).stream().filter(c -> player.getUUID().equals(c.ownerId()))
                .findFirst().orElse(null);
        test.assertTrue(craft != null && craft.blocks().size() == 40, "The long craft was not assembled");
        for (double end : new double[] {-9.5, 29.5}) {
            Vec3 eye = test.absoluteVec(new Vec3(end, 4.0, 5.5));
            var found = CraftEditing.nearest(test.getLevel(), eye, new Vec3(0, -1, 0), 4.5, 1f);
            test.assertTrue(found != null && found.craft() == craft, "A block at the end x=" + end + " of a long craft cannot be targeted");
        }
        craft.discard();
        test.succeed();
    }

    public static void aTiltedBlockInAPitIsHitFromAbove(GameTestHelper test) {
        for (int x = 3; x <= 7; x++) {
            for (int z = 3; z <= 7; z++) {
                test.setBlock(x, 1, z, Blocks.SANDSTONE);
                boolean ring = x == 3 || x == 7 || z == 3 || z == 7;
                for (int y = 2; y <= 4; y++) test.setBlock(x, y, z, ring ? Blocks.SANDSTONE : Blocks.AIR);
            }
        }
        test.setBlock(5, 2, 5, Blocks.OAK_PLANKS);
        test.setBlock(5, 3, 5, Blocks.OAK_PLANKS);
        ServerPlayer player = editor(test.getLevel());
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(5, 2, 5), new BlockPos(5, 3, 5));
        int lowest = craft.blocks().stream().mapToInt(c -> c.offset().getY()).min().orElse(0);
        CraftEditing.remove(craft, craft.blocks().stream().filter(b -> b.offset().getY() != lowest).toList());
        test.assertTrue(craft.blocks().size() == 1, "Expected a single-block craft");
        double[] state = craft.nativeState();
        var tilt = new org.joml.Quaternionf().rotateAxis((float) Math.toRadians(40), 0.6f, 0.2f, 0.77f).normalize();
        state[3] = tilt.x; state[4] = tilt.y; state[5] = tilt.z; state[6] = tilt.w;
        craft.applyNative(state, 0);
        Vec3 center = CraftEditing.worldCenter(craft, craft.blocks().getFirst().offset());
        int tried = 0;
        var bad = new java.util.ArrayList<String>();
        for (double dx = -0.5; dx <= 0.5; dx += 0.25) {
            for (double dz = -0.5; dz <= 0.5; dz += 0.25) {
                for (double up : new double[] {1.8, 2.6, 3.4}) {
                    Vec3 eye = center.add(dx, up, dz);
                    Vec3 view = center.subtract(eye).normalize();
                    player.setPos(eye.x, eye.y - player.getEyeHeight(), eye.z);
                    player.setYRot((float) Math.toDegrees(Math.atan2(-view.x, view.z)));
                    player.setYHeadRot(player.getYRot());
                    player.setXRot((float) Math.toDegrees(-Math.asin(view.y)));
                    tried++;
                    var found = CraftEditing.nearest(test.getLevel(), player.getEyePosition(), player.getViewVector(1f), 4.5, 1f);
                    if (found == null) {
                        var direct = CraftEditing.target(craft, player.getEyePosition(), player.getViewVector(1f), 4.5, 1f);
                        var area = new net.minecraft.world.phys.AABB(player.getEyePosition(), player.getEyePosition().add(player.getViewVector(1f).scale(4.5))).inflate(1);
                        bad.add("no craft hit at " + eye + " direct=" + (direct != null) + " bbox=" + craft.getBoundingBox().intersects(area)
                                + " view=" + player.getViewVector(1f) + " want=" + view + " eyeNow=" + player.getEyePosition());
                        continue;
                    }
                    var world = player.pick(4.5, 1f, false);
                    double distance = found.target().pick().distance();
                    if (world.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
                            && world.getLocation().distanceTo(player.getEyePosition()) < distance - 0.3) {
                        bad.add("terrain in front at " + eye + " world=" + world.getLocation().distanceTo(player.getEyePosition()) + " craft=" + distance);
                    }
                }
            }
        }
        craft.discard();
        test.assertTrue(bad.isEmpty(), bad.size() + " of " + tried + " clicks would be lost, e.g. " + bad.stream().limit(3).toList());
        test.succeed();
    }

    public static void aCraftDroppedOntoAnotherOneDoesNotBounce(GameTestHelper test) {
        floor(test);
        for (int x = 5; x <= 6; x++) {
            test.setBlock(x, 2, 5, Blocks.OAK_PLANKS);
            test.setBlock(x, 10, 5, Blocks.OAK_PLANKS);
        }
        ServerPlayer player = editor(test.getLevel());
        CraftEntity lower = assembleWithTool(test, player, new BlockPos(5, 2, 5), new BlockPos(6, 2, 5));
        CraftEntity upper = assembleWithTool(test, player, new BlockPos(5, 10, 5), new BlockPos(6, 10, 5));
        double[] fastestUp = {0};
        double[] fastestDown = {0};
        test.startSequence().thenWaitUntil(() -> {
            double vy = upper.comVelocity().y;
            fastestUp[0] = Math.max(fastestUp[0], vy);
            fastestDown[0] = Math.min(fastestDown[0], vy);
            test.assertTrue(fastestDown[0] < -8 && upper.speed() < 0.05 && lower.speed() < 0.05,
                    "The dropped craft has not come to rest yet");
        }).thenExecute(() -> {
            test.assertTrue(fastestUp[0] < 0.6, "A craft that fell at " + fastestDown[0] + " m/s rebounded upward at " + fastestUp[0] + " m/s");
            upper.discard();
            lower.discard();
        }).thenSucceed();
    }

    public static void blocksOfACraftRunVanillaTicks(GameTestHelper test) {
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        for (int x = 3; x <= 6; x++) {
            test.setBlock(x, 2, 4, Blocks.OAK_PLANKS);
            test.setBlock(x, 2, 5, Blocks.OAK_PLANKS);
        }
        test.setBlock(3, 3, 4, Blocks.FURNACE);
        test.setBlock(5, 3, 4, Blocks.REDSTONE_LAMP);
        test.setBlock(5, 3, 5, Blocks.LEVER.defaultBlockState().setValue(net.minecraft.world.level.block.LeverBlock.FACE,
                net.minecraft.world.level.block.state.properties.AttachFace.FLOOR));
        test.setBlock(6, 3, 4, Blocks.STONE);
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(3, 2, 4), new BlockPos(6, 3, 5));
        var plot = craft.plotLevel();
        BlockPos furnacePos = craft.plotPos(craft.cells().entrySet().stream().filter(e -> e.getValue().is(Blocks.FURNACE)).findFirst().orElseThrow().getKey());
        BlockPos lamp = craft.plotPos(craft.cells().entrySet().stream().filter(e -> e.getValue().is(Blocks.REDSTONE_LAMP)).findFirst().orElseThrow().getKey());
        BlockPos lever = craft.plotPos(craft.cells().entrySet().stream().filter(e -> e.getValue().is(Blocks.LEVER)).findFirst().orElseThrow().getKey());
        var furnace = (net.minecraft.world.level.block.entity.FurnaceBlockEntity) plot.getBlockEntity(furnacePos);
        test.assertTrue(furnace != null, "The furnace of a craft has no block entity");
        furnace.setItem(0, new ItemStack(Items.RAW_IRON));
        furnace.setItem(1, new ItemStack(Items.COAL));
        ((net.minecraft.world.level.block.LeverBlock) Blocks.LEVER).pull(plot.getBlockState(lever), plot, lever, null);
        test.assertTrue(plot.getBlockState(lamp).getValue(BlockStateProperties.LIT), "The lever of a craft did not light its lamp");
        ((net.minecraft.world.level.block.LeverBlock) Blocks.LEVER).pull(plot.getBlockState(lever), plot, lever, null);
        test.startSequence()
                .thenWaitUntil(() -> test.assertTrue(!plot.getBlockState(lamp).getValue(BlockStateProperties.LIT),
                        "The lamp of a craft did not get its scheduled tick"))
                .thenWaitUntil(() -> test.assertTrue(furnace.getItem(2).is(Items.IRON_INGOT), "The furnace of a craft did not smelt"))
                .thenExecute(() -> craft.discard()).thenSucceed();
    }

    static void relocateHeldBlock(GameTestHelper test) {
        floor(test);
        var player = editor(test.getLevel());
        player.setGameMode(GameType.CREATIVE);
        var cell = new BlockPos(5, 2, 5);
        test.setBlock(cell, Blocks.IRON_BLOCK);
        var craft = assembleWithTool(test, player, cell, cell);
        var physics = WorldPhysics.of(test.getLevel());
        physics.finishPoseBeforeHullEdit();
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Aerolith.TOW_STAFF.get()));
        player.setPos(craft.position().add(0, .65 - player.getEyeHeight(), -3));
        player.setYRot(0);
        player.setXRot(12);
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() == player.getId(), "Cannot grab single block");
        var target = craft.position().add(0, 0, 3);
        test.setBlock(5, 2, 8, Blocks.STONE);
        test.assertTrue(!CraftTransfer.relocate(craft, target, new org.joml.Quaternionf())
                && craft.staffHolder() == player.getId(), "Blocked transfer released grip");
        test.setBlock(5, 2, 8, Blocks.AIR);
        test.assertTrue(CraftTransfer.relocate(craft, target, new org.joml.Quaternionf())
                && craft.staffHolder() < 0 && craft.position().distanceTo(target) < .001, "Held block did not pass");
        craft.discard();
        test.succeed();
    }

    public static void towStaffMovesACraftOnlyWhileHeldInCreative(GameTestHelper test) {
        floor(test);
        var player = editor(test.getLevel());
        for (int x = 4; x <= 6; x++) {
            test.setBlock(x, 2, 5, Blocks.OAK_PLANKS);
            for (int z = 4; z <= 6; z++) test.setBlock(x, 4, z, Blocks.STONE);
        }
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(4, 2, 5), new BlockPos(6, 2, 5));
        double startY = craft.getY();
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Aerolith.TOW_STAFF.get()));
        player.setPos(craft.position().add(0, 0.65 - player.getEyeHeight(), -3));
        player.setYRot(0);
        player.setXRot(12);
        WorldPhysics physics = WorldPhysics.of(test.getLevel());
        player.setGameMode(GameType.SURVIVAL);
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() < 0, "The staff grabbed a craft in survival");
        player.setGameMode(GameType.CREATIVE);
        test.setBlock(5, 2, 4, Blocks.STONE);
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() < 0, "The staff grabbed through terrain");
        test.setBlock(5, 2, 4, Blocks.AIR);
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() == player.getId(), "The staff did not grab an aimed-at craft in creative");
        player.setXRot(-35);
        test.startSequence().thenIdle(32).thenExecute(() -> {
            test.assertTrue(craft.getY() - startY > 0.6, "The craft did not follow the staff upwards");
            test.assertTrue(craft.getBoundingBox().maxY < test.absolutePos(new BlockPos(5, 4, 5)).getY() + 0.12,
                    "The staff dragged the craft through the ceiling");
            physics.staffInput(player, TowStaffInput.TOGGLE);
            test.assertTrue(craft.staffHolder() < 0, "The second use did not release the hull");
        }).thenWaitUntil(() -> test.assertTrue(craft.getY() - startY < 0.25, "The released craft did not fall"))
                .thenExecute(craft::discard).thenSucceed();
    }

    public static void towStaffPinsTheHeldCraftWithoutLosingItsCollisions(GameTestHelper test) {
        floor(test);
        ServerLevel level = test.getLevel();
        ServerPlayer player = editor(level);
        player.setGameMode(GameType.CREATIVE);
        List<CraftBlock> cube = List.of(new CraftBlock(BlockPos.ZERO, Blocks.OAK_PLANKS.defaultBlockState()));
        CraftEntity craft = StructureTransfer.create(level, cube, test.absoluteVec(new Vec3(5.5, 6.5, 5.5)), player.getUUID());
        test.assertTrue(craft != null, "Cannot create the craft to pin");
        player.setPos(craft.position().add(0, -player.getEyeHeight(), -3));
        player.setYRot(0);
        player.setXRot(0);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Aerolith.TOW_STAFF.get()));
        WorldPhysics physics = WorldPhysics.of(level);
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() == player.getId(), "The staff did not start holding the craft");
        player.setXRot(-30);
        Vec3[] pinned = {null};
        CraftEntity[] landing = {null};
        test.startSequence().thenIdle(2).thenExecute(() -> {
            test.assertTrue(craft.speed() > 0.5, "The test craft must be moving when pinned");
            player.setYRot(90); // No longer aiming at it: the press still applies to the held craft.
            physics.staffInput(player, TowStaffInput.PIN);
            test.assertTrue(craft.anchored() && craft.staffHolder() < 0 && craft.speed() == 0 && craft.spin() == 0,
                    "Pinning must stop both the grip and all motion");
            test.assertTrue(!physics.impulseAt(craft, new Vec3(0, 2000, 0), craft.position()), "A pinned craft accepted an impulse");
            pinned[0] = craft.position();
            CraftEntity savedCopy = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
            load(savedCopy, save(craft));
            test.assertTrue(savedCopy.anchored(), "The pinned state was not saved");
            landing[0] = StructureTransfer.create(level, cube, pinned[0].add(0, 3, 0), UUID.randomUUID());
            test.assertTrue(landing[0] != null, "Cannot create the falling craft");
        }).thenWaitUntil(() -> {
            test.assertTrue(pinned[0].equals(craft.position()), "The pinned craft drifted");
            test.assertTrue(Math.abs(landing[0].getY() - pinned[0].y - 1.0) < 0.1 && landing[0].speed() < 0.2,
                    "A falling craft did not land on the pinned craft");
        }).thenExecute(() -> {
            landing[0].discard();
            player.setPos(craft.position().add(0, -player.getEyeHeight(), -3));
            player.setYRot(0);
            player.setXRot(0);
            physics.staffInput(player, TowStaffInput.PIN);
            test.assertTrue(!craft.anchored() && craft.speed() == 0, "Unpinning restored old momentum or did not work");
        }).thenWaitUntil(() -> test.assertTrue(craft.getY() < pinned[0].y - 0.5, "The unpinned craft did not fall"))
                .thenExecute(craft::discard).thenSucceed();
    }

    public static void towStaffAdjustsDistanceAndRotates(GameTestHelper test) {
        floor(test);
        var level = test.getLevel();
        var player = editor(level);
        player.setGameMode(GameType.CREATIVE);
        player.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Aerolith.TOW_STAFF.get()));
        Vec3 start = test.absoluteVec(new Vec3(5.5, 8.5, 5.5));
        CraftEntity craft = StructureTransfer.create(level, List.of(new CraftBlock(BlockPos.ZERO, Blocks.OAK_PLANKS.defaultBlockState())),
                start, player.getUUID());
        test.assertTrue(craft != null, "Cannot create the craft to rotate");
        player.setPos(start.add(0, -player.getEyeHeight(), -130));
        player.setYRot(0);
        player.setXRot(0);
        WorldPhysics physics = WorldPhysics.of(level);
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() < 0, "The staff grabbed beyond its range");
        // Same spot as the other staff tests: the test template has blocks closer to the craft than that.
        player.setPos(craft.position().add(0, -player.getEyeHeight(), -3));
        physics.staffInput(player, TowStaffInput.PIN);
        test.assertTrue(craft.anchored(), "Could not pin the distant craft");
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() == player.getId() && !craft.anchored(), "The off-hand staff did not unpin and grab");
        physics.staffInput(player, TowStaffInput.adjust(Float.NaN, 0, 0));
        physics.staffInput(player, TowStaffInput.adjust(3, 0.6f, 0));
        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(craft.getZ() - start.z > 2, "Increasing the staff distance did not move the craft away");
            test.assertTrue(craft.orientation(1).y > 0.20, "Rotating the staff did not turn the craft");
        }).thenExecute(() -> player.setItemInHand(InteractionHand.OFF_HAND, ItemStack.EMPTY))
                .thenWaitUntil(() -> test.assertTrue(craft.staffHolder() < 0, "Putting away the staff did not release the craft"))
                .thenExecute(craft::discard).thenSucceed();
    }

    public static void towStaffKeepsUpWithAFastCursor(GameTestHelper test) {
        var level = test.getLevel();
        var player = editor(level);
        player.setGameMode(GameType.CREATIVE);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Aerolith.TOW_STAFF.get()));
        Vec3 start = test.absoluteVec(new Vec3(5.5, 8.5, 5.5));
        CraftEntity craft = StructureTransfer.create(level, List.of(new CraftBlock(BlockPos.ZERO, Blocks.OAK_PLANKS.defaultBlockState())),
                start, player.getUUID());
        test.assertTrue(craft != null, "Cannot create the craft to drag");
        player.setPos(craft.position().add(0, -player.getEyeHeight(), -3));
        player.setYRot(0);
        player.setXRot(0);
        WorldPhysics physics = WorldPhysics.of(level);
        physics.staffInput(player, TowStaffInput.TOGGLE);
        test.assertTrue(craft.staffHolder() == player.getId(), "The staff did not grab the craft");
        physics.staffInput(player, TowStaffInput.adjust(30, 0, 0));
        player.setXRot(-90);
        // Reaching a far cursor is limited by the test area, so the speed the craft gets up to is measured (the old pull stopped at 6 m/s).
        double[] fastest = {0};
        test.startSequence().thenWaitUntil(() -> {
            fastest[0] = Math.max(fastest[0], craft.speed());
            test.assertTrue(fastest[0] > 20, "The craft did not keep up with the cursor: fastest " + fastest[0] + " m/s, holder " + craft.staffHolder());
        }).thenExecute(() -> {
            physics.staffInput(player, TowStaffInput.TOGGLE);
            craft.discard();
        }).thenSucceed();
    }

    public static void litTntAppearsOnTheDeckAndDamagesItsCraft(GameTestHelper test) {
        floor(test);
        var level = test.getLevel();
        var player = editor(level);
        for (int x = 4; x <= 6; x++) for (int z = 4; z <= 6; z++) test.setBlock(x, 2, z, Blocks.OAK_PLANKS);
        test.setBlock(5, 3, 5, Blocks.TNT);
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(4, 2, 4), new BlockPos(6, 3, 6));
        BlockPos offset = BlockPos.ZERO.above();
        Vec3 at = CraftEditing.worldCenter(craft, offset);
        player.setPos(at.add(0, 2 - player.getEyeHeight(), 0));
        player.setXRot(90);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Items.FLINT_AND_STEEL));
        craft.interact(player, InteractionHand.MAIN_HAND);
        test.assertTrue(craft.plotLevel().getBlockState(craft.plotPos(offset)).isAir(), "The lit TNT block was not removed");
        var primed = level.getEntitiesOfClass(PrimedTnt.class, craft.getBoundingBox().inflate(4));
        test.assertTrue(primed.size() == 1, "Primed TNT did not appear in the visible world");
        PrimedTnt tnt = primed.getFirst();
        test.assertTrue(tnt.getOwner() == player && tnt.getFuse() == 80 && tnt.position().distanceTo(at.subtract(0, 0.5, 0)) < 0.01,
                "Primed TNT lost its igniter, fuse or deck position");
        var hidden = craft.plotLevel().getEntitiesOfClass(PrimedTnt.class, new net.minecraft.world.phys.AABB(craft.plotPos(offset)).inflate(1));
        test.assertTrue(hidden.isEmpty(), "A duplicate TNT was left in the hidden plot");
        test.startSequence().thenIdle(20).thenExecute(() -> {
            test.assertTrue(tnt.getY() >= craft.getBoundingBox().maxY - 0.12, "Primed TNT fell through the deck");
            tnt.setFuse(1);
        }).thenWaitUntil(() -> test.assertTrue(tnt.isRemoved() && (craft.isRemoved() || craft.blocks().size() < 9),
                "TNT exploded without damaging the raft")).thenExecute(craft::discard).thenSucceed();
    }

    public static void waterPouredIntoACraftFlowsAndStaysInIt(GameTestHelper test) {
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        for (int x = 3; x <= 7; x++) {
            for (int z = 3; z <= 7; z++) test.setBlock(x, 2, z, Blocks.OAK_PLANKS);
        }
        for (int x = 3; x <= 7; x++) {
            for (int z = 3; z <= 7; z++) {
                if (x == 3 || x == 7 || z == 3 || z == 7) test.setBlock(x, 3, z, Blocks.OAK_PLANKS);
            }
        }
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(3, 2, 3), new BlockPos(7, 3, 7));
        var plot = craft.plotLevel();
        BlockPos middle = craft.plotPos(new BlockPos(0, 1, 0));
        plot.setBlockAndUpdate(middle, Blocks.WATER.defaultBlockState());
        test.startSequence().thenWaitUntil(() -> {
            long wet = craft.cells().values().stream().filter(s -> s.is(Blocks.WATER)).count();
            test.assertTrue(wet >= 5, "Water poured into a craft did not spread across it, wet cells: " + wet);
            test.assertTrue(craft.blocks().stream().noneMatch(b -> b.state().is(Blocks.WATER)),
                    "Water must not become part of the hull");
        }).thenExecute(() -> craft.discard()).thenSucceed();
    }

    public static void waterNeverLeavesTheBoxOfACraft(GameTestHelper test) {
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        for (int x = 3; x <= 7; x++) {
            for (int z = 3; z <= 7; z++) {
                test.setBlock(x, 2, z, Blocks.OAK_PLANKS);
                if (x == 3 || x == 7 || z == 3 || z == 7) test.setBlock(x, 3, z, Blocks.OAK_PLANKS);
            }
        }
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(3, 2, 3), new BlockPos(7, 3, 7));
        var plot = craft.plotLevel();
        // Open the middle of one wall, so water can reach the edge of the craft, and pour into the centre.
        var gap = craft.blocks().stream().filter(b -> b.offset().equals(new BlockPos(2, 1, 0))).findFirst().orElseThrow();
        CraftEditing.remove(craft, List.of(gap));
        plot.setBlockAndUpdate(craft.plotPos(new BlockPos(0, 1, 0)), Blocks.WATER.defaultBlockState());
        test.startSequence().thenWaitUntil(() -> {
            long wet = craft.cells().values().stream().filter(CraftEntity::isFluid).count();
            test.assertTrue(wet >= 9, "Water did not fill the craft, wet cells: " + wet);
        }).thenIdle(60).thenExecute(() -> {
            for (var cell : craft.cells().entrySet()) {
                if (CraftEntity.isFluid(cell.getValue())) {
                    test.assertTrue(craft.holdsFluid(craft.plotPos(cell.getKey())), "Water spread out of the craft to " + cell.getKey());
                }
            }
            craft.discard();
        }).thenSucceed();
    }

    public static void entitiesSwimInTheWaterOfACraft(GameTestHelper test) {
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        for (int x = 3; x <= 7; x++) {
            for (int z = 3; z <= 7; z++) {
                test.setBlock(x, 2, z, Blocks.OAK_PLANKS);
                if (x == 3 || x == 7 || z == 3 || z == 7) test.setBlock(x, 3, z, Blocks.OAK_PLANKS);
            }
        }
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(3, 2, 3), new BlockPos(7, 3, 7));
        var plot = craft.plotLevel();
        for (int x = -1; x <= 1; x++) {
            for (int z = -1; z <= 1; z++) plot.setBlockAndUpdate(craft.plotPos(new BlockPos(x, 1, z)), Blocks.WATER.defaultBlockState());
        }
        var wet = test.spawn(net.minecraft.world.entity.EntityTypes.PIG, 5, 4, 5);
        wet.setPos(CraftEditing.worldCenter(craft, new BlockPos(0, 1, 0)));
        var dry = test.spawn(net.minecraft.world.entity.EntityTypes.PIG, 12, 4, 5);
        // The raft is dropped, and falls faster than a pig sinks.
        test.startSequence().thenIdle(8).thenWaitUntil(() -> test.assertTrue(craft.speed() < 0.1, "The raft has not landed")).thenIdle(8).thenExecute(() -> {
            test.assertTrue(wet.isInWater(), "An entity in the water of a craft does not swim");
            test.assertTrue(!dry.isInWater(), "An entity beside the craft is in water");
            wet.discard();
            dry.discard();
            craft.discard();
        }).thenSucceed();
    }

    public static void wideCraftFallsNearTheBottomOfTheWorld(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        // The 26.3 GameTest preset fills the bottom 68 layers with bedrock and sandstone. Make room to fall near minY.
        Vec3 center = test.absoluteVec(new Vec3(5.5, 0, 97.5));
        var chunk = net.minecraft.world.level.ChunkPos.containing(BlockPos.containing(center));
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) level.setChunkForced(chunk.x() + x, chunk.z() + z, true);
        Vec3 start = new Vec3(center.x, level.getMinY() + 6.0, center.z);
        BlockPos bottom = BlockPos.containing(center.x, level.getMinY() + 1, center.z);
        for (BlockPos pos : BlockPos.betweenClosed(bottom.offset(-26, 0, -1), bottom.offset(26, 6, 1))) {
            level.setBlock(pos, Blocks.AIR.defaultBlockState(), Plots.QUIET);
        }
        List<CraftBlock> blocks = new java.util.ArrayList<>();
        for (int x = -25; x <= 25; x++) blocks.add(new CraftBlock(new BlockPos(x, 0, 0), Blocks.OAK_PLANKS.defaultBlockState()));
        CraftEntity craft = StructureTransfer.create(level, blocks, start, UUID.randomUUID());
        test.assertTrue(craft != null, "Cannot make a wide craft");
        test.startSequence().thenWaitUntil(() -> test.assertTrue(craft.getY() < start.y - 0.5,
                "Wide craft froze at low altitude (y=" + craft.getY() + ", simulated=" + WorldPhysics.of(level).isSimulated(craft) + ")"))
                .thenExecute(craft::discard).thenSucceed();
    }

    public static void craftsFallFromAnyHeightAndAreNotTakenByTheVoid(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        Vec3 center = test.absoluteVec(new Vec3(5.5, 0, 97.5));
        var chunk = net.minecraft.world.level.ChunkPos.containing(BlockPos.containing(center));
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) level.setChunkForced(chunk.x() + x, chunk.z() + z, true);
        var block = List.of(new CraftBlock(BlockPos.ZERO, Blocks.OAK_PLANKS.defaultBlockState()));
        double[] heights = {level.getMaxY() + 400.0, level.getMinY() - 90.0};
        CraftEntity[] crafts = new CraftEntity[heights.length];
        for (int i = 0; i < heights.length; i++) {
            crafts[i] = StructureTransfer.create(level, block, new Vec3(center.x, heights[i], center.z), UUID.randomUUID());
            test.assertTrue(crafts[i] != null, "Cannot make a craft at " + heights[i]);
        }
        test.startSequence().thenWaitUntil(() -> {
            for (int i = 0; i < heights.length; i++) {
                test.assertTrue(!crafts[i].isRemoved(), "The craft at " + heights[i] + " was removed");
                test.assertTrue(crafts[i].getY() < heights[i] - 2.0, "The craft at " + heights[i] + " stopped falling: " + crafts[i].getY());
            }
        }).thenExecute(() -> {
            for (CraftEntity craft : crafts) craft.discard();
        }).thenSucceed();
    }

    /**
     * The engine benchmark. It only runs when AEROLITH_BENCH is set (AEROLITH_BENCH=1 ./gradlew runGameTestServer), alone in its
     * own batch so that no other test loads the server while it is timed; the results are in the log under "Benchmark".
     */
    public static void engineBenchmark(GameTestHelper test) {
        if (System.getenv("AEROLITH_BENCH") == null) {
            test.succeed();
            return;
        }
        var level = test.getLevel();
        Vec3 center = test.absoluteVec(new Vec3(5, 1, 5));
        var chunk = net.minecraft.world.level.ChunkPos.containing(BlockPos.containing(center));
        for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) level.setChunkForced(chunk.x() + x, chunk.z() + z, true);
        int[][] scenarios = {{1, 60, 0}, {16, 16, 0}, {48, 8, 0}, {16, 16, 1}};
        var sequence = test.startSequence();
        for (int[] scenario : scenarios) {
            String[] error = {null};
            sequence = sequence.thenExecute(() -> Bench.start(level, center, scenario[0], scenario[1], 300, scenario[2] == 1,
                    (ok, report) -> {
                        if (!ok) error[0] = report;
                        Aerolith.LOG.info("\n{}", report);
                    })).thenWaitUntil(() -> test.assertTrue(!Bench.running(), "benchmark running"))
                    .thenExecute(() -> test.assertTrue(error[0] == null, error[0]));
        }
        sequence.thenExecute(() -> {
            for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) level.setChunkForced(chunk.x() + x, chunk.z() + z, false);
        }).thenSucceed();
    }

    public static void breakingAChestOfACraftSpillsItsContentsIntoTheWorld(GameTestHelper test) {
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        for (int x = 3; x <= 5; x++) test.setBlock(x, 2, 4, Blocks.OAK_PLANKS);
        test.setBlock(4, 3, 4, Blocks.CHEST);
        var chest = (net.minecraft.world.level.block.entity.ChestBlockEntity) level.getBlockEntity(test.absolutePos(new BlockPos(4, 3, 4)));
        chest.setItem(0, new ItemStack(Items.APPLE, 4));
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(3, 2, 4), new BlockPos(5, 3, 4));
        var block = craft.blocks().stream().filter(b -> b.state().is(Blocks.CHEST)).findFirst().orElseThrow();
        player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
        player.setPos(craft.position().add(0, 5, 0));
        Vec3 aim = CraftEditing.worldCenter(craft, block.offset());
        player.setPos(aim.x, aim.y + 2 - player.getEyeHeight(), aim.z);
        player.setXRot(90);
        for (int i = 0; i < 400 && craft.blocks().stream().anyMatch(b -> b.state().is(Blocks.CHEST)); i++) craft.skipAttackInteraction(player);
        test.assertTrue(craft.blocks().stream().noneMatch(b -> b.state().is(Blocks.CHEST)), "The chest of a craft could not be broken");
        var items = level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class, craft.getBoundingBox().inflate(4));
        test.assertTrue(items.stream().anyMatch(i -> i.getItem().is(Items.APPLE) && i.getItem().getCount() == 4),
                "What a broken chest held must appear next to the craft in the world, found " + items);
        test.assertTrue(items.stream().anyMatch(i -> i.getItem().is(Items.CHEST)), "A broken chest must drop itself");
        items.forEach(net.minecraft.world.entity.Entity::discard);
        craft.discard();
        test.succeed();
    }

    public static void craftsSavedBeforePlotStorageMoveIntoAPlot(GameTestHelper test) {
        var level = test.getLevel();
        var saved = new CompoundTag();
        var list = new net.minecraft.nbt.ListTag();
        BlockState[] states = {Blocks.OAK_PLANKS.defaultBlockState(), Blocks.STONE_BRICKS.defaultBlockState(), Blocks.WOOL.pick(net.minecraft.world.item.DyeColor.RED).defaultBlockState()};
        for (int i = 0; i < states.length; i++) {
            var entry = new CompoundTag();
            entry.putLong("Offset", new BlockPos(i, 0, 0).asLong());
            entry.put("State", net.minecraft.nbt.NbtUtils.writeBlockState(states[i]));
            list.add(entry);
        }
        saved.put("Hull", list);
        UUID owner = UUID.randomUUID();
        saved.store("Owner", net.minecraft.core.UUIDUtil.CODEC, owner);
        CraftEntity craft = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        load(craft, saved);
        test.assertTrue(craft.plotId() >= 0 && craft.blocks().size() == 3 && craft.hull() != null, "An old craft did not move into a plot");
        for (int i = 0; i < states.length; i++) {
            test.assertTrue(craft.plotLevel().getBlockState(craft.plotPos(new BlockPos(i, 0, 0))) == states[i], "Block " + i + " was not written to the plot");
        }
        var again = save(craft);
        test.assertTrue(again.contains("PlotId") && !again.contains("Hull"), "The migrated craft must save in the new format");
        craft.discard();
        test.succeed();
    }

    public static void spawnCommandMakesAsManyCraftsOfThatSize(GameTestHelper test) {
        var level = test.getLevel();
        BlockPos at = test.absolutePos(new BlockPos(5, 60, 5));
        var chunk = net.minecraft.world.level.ChunkPos.containing(at);
        for (int x = -3; x <= 3; x++) for (int z = -3; z <= 3; z++) level.setChunkForced(chunk.x() + x, chunk.z() + z, true);
        var source = level.getServer().createCommandSourceStack().withLevel(level).withPosition(Vec3.atCenterOf(at)).withSuppressedOutput();
        // Something in the way: the place is passed over, not filled.
        BlockPos rock = at.above().south(4);
        level.setBlockAndUpdate(rock, Blocks.STONE.defaultBlockState());
        var commands = level.getServer().getCommands();
        commands.performPrefixedCommand(source, "aerolith spawn 40 3 2 5 minecraft:stone");
        commands.performPrefixedCommand(source, "aerolith spawn 1 " + (CraftSpawner.MAX_SIDE + 1) + " 2 2");
        commands.performPrefixedCommand(source, "aerolith spawn 1 101 100 100");
        commands.performPrefixedCommand(source, "aerolith spawn 1 2 2 2 minecraft:torch");
        test.startSequence().thenIdle(40).thenExecute(() -> {
            var made = HullCollisions.crafts(level).stream().filter(c -> c.entityTags().contains(CraftSpawner.TAG)).toList();
            test.assertTrue(made.size() == 40, "Expected 40 crafts, got " + made.size());
            for (CraftEntity craft : made) {
                var b = craft.hull().localBounds;
                test.assertTrue(craft.blocks().size() == 30 && b.getXsize() == 3 && b.getYsize() == 2 && b.getZsize() == 5
                        && WorldPhysics.of(level).isSimulated(craft), "A craft has the wrong size or is not simulated: " + b);
            }
            test.assertTrue(level.getBlockState(rock).is(Blocks.STONE), "A block in the way is gone");
            made.forEach(CraftEntity::discard);
            level.setBlockAndUpdate(rock, Blocks.AIR.defaultBlockState());
        }).thenSucceed();
    }

    public static void boundsOfATurnedCraftTouchItsCorners(GameTestHelper test) {
        CraftEntity craft = StructureTransfer.create(test.getLevel(), List.of(new CraftBlock(BlockPos.ZERO, Blocks.STONE.defaultBlockState()),
                new CraftBlock(BlockPos.ZERO.above(), Blocks.STONE.defaultBlockState())), test.absoluteVec(new Vec3(5, 6, 5)), UUID.randomUUID());
        var turned = new org.joml.Quaternionf().rotationXYZ(0.4f, 1.9f, -0.8f);
        double[] state = craft.nativeState();
        state[3] = turned.x;
        state[4] = turned.y;
        state[5] = turned.z;
        state[6] = turned.w;
        craft.applyNative(state, 0);
        net.minecraft.world.phys.AABB expected = null;
        for (int i = 0; i < 8; i++) {
            Vec3 p = craft.position().add(Hull.rotate(turned, new Vec3((i & 1) - 0.5, (i & 2) - 0.5, (i >> 2) - 0.5)));
            var point = new net.minecraft.world.phys.AABB(p, p);
            expected = expected == null ? point : expected.minmax(point);
        }
        var box = craft.getBoundingBox();
        test.assertTrue(box.getMinPosition().distanceTo(expected.getMinPosition()) < 1e-5
                && box.getMaxPosition().distanceTo(expected.getMaxPosition()) < 1e-5, "Expected " + expected + ", got " + box);
        craft.discard();
        test.succeed();
    }

    public static void firstImpulseCannotCrossAnUnclaimedTerrainTile(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        // Above the barriers around the test: where a tile begins, and so where the cube starts, may be beyond them.
        BlockPos here = test.absolutePos(new BlockPos(5, 40, 5));
        var chunk = net.minecraft.world.level.ChunkPos.containing(here);
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) level.setChunkForced(chunk.x() + x, chunk.z() + z, true);
        int wallX = Math.floorDiv(here.getX() + Terrain.TILE / 2, Terrain.TILE) * Terrain.TILE;
        BlockPos wall = new BlockPos(wallX, here.getY(), here.getZ());
        Vec3 start = new Vec3(wallX - 3.125, wall.getY() + 0.5, wall.getZ() + 0.5);
        CraftEntity[] craft = {null};
        // Forced chunks load asynchronously. The cube must launch on its first tick with the surrounding terrain ready.
        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(level.isPositionEntityTicking(BlockPos.containing(start)), "Launch chunk is not ticking yet");
            for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                test.assertTrue(level.getChunkSource().getChunkNow(chunk.x() + x, chunk.z() + z) != null, "Surrounding chunk not loaded yet");
            }
        }).thenExecute(() -> {
            level.setBlockAndUpdate(wall, Blocks.STONE.defaultBlockState());
            craft[0] = StructureTransfer.create(level, List.of(new CraftBlock(BlockPos.ZERO, Blocks.OAK_PLANKS.defaultBlockState())),
                    start, UUID.randomUUID());
            test.assertTrue(craft[0] != null && WorldPhysics.of(level).impulseAt(craft[0], new Vec3(craft[0].hull().mass * 80, 0, 0), start),
                    "Could not launch test cube");
        }).thenIdle(2).thenExecute(() -> {
            double x = craft[0].getX();
            test.assertTrue(x > start.x + 1 && x <= wallX - 0.45,
                    "The first impulse must reach the wall without crossing it: x=" + x + ", wall=" + wallX);
            craft[0].discard();
            level.setBlockAndUpdate(wall, Blocks.AIR.defaultBlockState());
        }).thenSucceed();
    }

    public static void earlyPlotLookupPreservesSavedChestButNotDiscardedChest(GameTestHelper test) {
        var plot = Plots.level(test.getLevel().getServer());
        int id = Plots.allocate(plot);
        BlockPos pos = PlotGrid.origin(id);
        long key = PlotGrid.chunkKey(pos);
        var disk = plot.getChunkSource().chunkMap;
        try {
            Plots.write(plot, pos, List.of(new Plots.Moved(BlockPos.ZERO, Blocks.CHEST.defaultBlockState(), null)));
            PlotChunks.keep(plot, key);
            ((ChestBlockEntity) plot.getBlockEntity(pos)).setItem(2, new ItemStack(Items.DIAMOND, 7));
            PlotChunks.letGo(plot, key);
            disk.synchronize(true).join();
            test.assertTrue(disk.read(net.minecraft.world.level.ChunkPos.unpack(key)).join().isPresent(), "No plot chunk was saved");
            // An ordinary block lookup, before any craft claims its saved chunks.
            test.assertTrue(plot.getBlockEntity(pos) instanceof ChestBlockEntity chest && chest.getItem(2).is(Items.DIAMOND)
                    && chest.getItem(2).getCount() == 7, "An early lookup hid a saved chest behind an empty chunk");
            PlotChunks.discard(plot, key);
            test.assertTrue(plot.getBlockState(pos).isAir(), "A discarded plot remained visible");
            PlotChunks.letGo(plot, key);
            PlotChunks.save(plot, true);
            disk.synchronize(true).join();
            test.assertTrue(disk.read(net.minecraft.world.level.ChunkPos.unpack(key)).join().isEmpty(), "Looking at an empty plot cancelled its deletion");
            test.succeed();
        } finally {
            PlotChunks.discard(plot, key);
            Plots.release(plot, id);
        }
    }

    public static void entitySpawningItemsAreNotSpentOnACraft(GameTestHelper test) {
        var level = test.getLevel();
        ServerPlayer player = editor(level);
        test.setBlock(5, 2, 5, Blocks.OAK_PLANKS);
        test.setBlock(6, 2, 5, Blocks.OAK_PLANKS);
        CraftEntity craft = assembleWithTool(test, player, new BlockPos(5, 2, 5), new BlockPos(6, 2, 5));
        var frames = new ItemStack(Items.ITEM_FRAME, 3);
        player.setItemInHand(InteractionHand.MAIN_HAND, frames);
        Vec3 above = craft.position().add(0, 2.5, 0);
        player.setPos(above.x, above.y - player.getEyeHeight(), above.z);
        player.setXRot(90);
        craft.interact(player, InteractionHand.MAIN_HAND);
        test.assertTrue(frames.getCount() == 3, "An item frame was spent on a craft");
        craft.discard();
        test.succeed();
    }

    public static void everyBlockWithAShapeCanBeAimedAtOnACraft(GameTestHelper test) {
        var failures = new java.util.ArrayList<String>();
        int tested = 0;
        BlockState stone = Blocks.STONE.defaultBlockState();
        for (net.minecraft.world.level.block.Block block : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                if (state.isAir() || CraftEntity.isFluid(state)) continue;
                var boxes = Materials.boxes(state).isEmpty() ? Materials.outline(state) : Materials.boxes(state);
                if (boxes.isEmpty()) continue;
                tested++;
                BlockPos at = new BlockPos(6, 0, 0);
                Hull hull = new Hull(List.of(new CraftBlock(BlockPos.ZERO, stone), new CraftBlock(at, state)));
                for (var box : boxes) {
                    Vec3 center = box.getCenter().add(at.getX() - 0.5, at.getY() - 0.5, at.getZ() - 0.5);
                    for (Direction side : Direction.values()) {
                        Vec3 normal = side.getUnitVec3();
                        var pick = hull.pick(center.add(normal.scale(3)), normal.scale(-1), 6);
                        if (pick == null || pick.block().state() != state) failures.add(state + " from " + side);
                    }
                }
            }
        }
        test.assertTrue(tested > 500, "Too few block states were tested: " + tested);
        test.assertTrue(failures.isEmpty(), failures.size() + " block shapes cannot be aimed at, e.g. " + failures.stream().limit(6).toList());
        test.succeed();
    }

    public static void everySupportedBlockStateCanBePickedFromEverySide(GameTestHelper test) {
        var failures = new java.util.ArrayList<String>();
        int tested = 0;
        for (net.minecraft.world.level.block.Block block : net.minecraft.core.registries.BuiltInRegistries.BLOCK) {
            for (BlockState state : block.getStateDefinition().getPossibleStates()) {
                if (!Materials.supported(state)) continue;
                tested++;
                Hull hull = new Hull(List.of(new CraftBlock(BlockPos.ZERO, state)));
                for (var box : Materials.boxes(state)) {
                    Vec3 center = box.getCenter().subtract(0.5, 0.5, 0.5);
                    for (Direction side : Direction.values()) {
                        Vec3 normal = side.getUnitVec3();
                        var pick = hull.pick(center.add(normal.scale(3)), normal.scale(-1), 6);
                        if (pick == null || pick.block().state() != state) {
                            failures.add(state + " from " + side);
                        }
                    }
                }
            }
        }
        test.assertTrue(tested > 100, "Too few block states were tested: " + tested);
        test.assertTrue(failures.isEmpty(), failures.size() + " of " + tested + " states cannot be targeted, e.g. "
                + failures.stream().limit(5).toList());
        test.succeed();
    }

    public static void assemblingInsideAnotherCraftIsRefused(GameTestHelper test) {
        floor(test);
        test.setBlock(5, 2, 5, Blocks.OAK_PLANKS);
        ServerPlayer player = editor(test.getLevel());
        CraftEntity first = assembleWithTool(test, player, new BlockPos(5, 2, 5), new BlockPos(5, 2, 5));
        // The world block now overlaps the craft that stands in the same space.
        test.setBlock(5, 2, 5, Blocks.STONE);
        BlockPos at = test.absolutePos(new BlockPos(5, 2, 5));
        test.assertTrue(StructureTransfer.assemble(test.getLevel(), player, at, at) == null,
                "Assembling blocks that overlap another craft would launch both");
        test.assertBlockPresent(Blocks.STONE, new BlockPos(5, 2, 5));
        first.discard();
        test.succeed();
    }

    public static void creatureOnDeckCountsAsLoad(GameTestHelper test) {
        floor(test);
        for (int x = 4; x <= 6; x++) {
            for (int z = 4; z <= 6; z++) test.setBlock(x, 2, z, Blocks.OAK_PLANKS);
        }
        CraftEntity craft = assembleWithTool(test, editor(test.getLevel()), new BlockPos(4, 2, 4), new BlockPos(6, 2, 6));
        var pig = test.spawn(net.minecraft.world.entity.EntityTypes.PIG, 5.5f, 4.5f, 5.5f);
        test.startSequence().thenWaitUntil(() -> test.assertTrue(
                HullCollisions.supportedMobs(craft).stream().anyMatch(s -> s.entity() == pig) && CraftLoads.mass(pig) > 50,
                "A pig standing on the deck must be a supported load")
        ).thenExecute(() -> { pig.discard(); craft.discard(); }).thenSucceed();
    }

    private static void floor(GameTestHelper test) {
        for (int x = 2; x <= 8; x++) {
            for (int z = 2; z <= 8; z++) test.setBlock(x, 1, z, Blocks.STONE);
        }
    }

    public static void goldRaftsStayOnAnOakRaftWithoutJitter(GameTestHelper test) {
        floor(test);
        Vec3 at = Vec3.atCenterOf(test.absolutePos(new BlockPos(5, 2, 5)));
        var wood = new ArrayList<CraftBlock>();
        var gold = new ArrayList<CraftBlock>();
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                BlockPos cell = new BlockPos(x, 0, z);
                wood.add(new CraftBlock(cell, Blocks.OAK_PLANKS.defaultBlockState()));
                if (Math.abs(x) <= 1 && Math.abs(z) <= 1) gold.add(new CraftBlock(cell, Blocks.GOLD_BLOCK.defaultBlockState()));
            }
        }
        var level = test.getLevel();
        var stack = new ArrayList<CraftEntity>();
        CraftEntity deck = StructureTransfer.create(level, wood, at.add(0, 0.5, 0), UUID.randomUUID());
        test.assertTrue(deck != null, "Could not create the oak raft");
        stack.add(deck);
        test.startSequence().thenIdle(60).thenExecute(() -> {
            for (int i = 0; i < 6; i++) {
                CraftEntity raft = StructureTransfer.create(level, gold, at.add(0, 1.4 + i * 1.25, 0), UUID.randomUUID());
                test.assertTrue(raft != null, "Could not create a gold raft");
                stack.add(raft);
            }
        }).thenExecuteFor(100, () -> {
            double lower = at.y - 1;
            for (CraftEntity raft : stack) {
                test.assertTrue(raft.getY() - lower > 0.92, "Raft sank into its support: " + (raft.getY() - lower) + " m between centres");
                lower = raft.getY();
            }
        }).thenExecuteFor(25, () -> {
            for (int i = 0; i < stack.size(); i++) {
                CraftEntity raft = stack.get(i);
                test.assertTrue(Math.abs(raft.getY() - (at.y + i)) < 0.08 && raft.speed() < 0.02 && raft.spin() < 0.02,
                        "Raft " + i + " is not still at its resting height: y=" + raft.getY() + ", speed=" + raft.speed());
            }
        }).thenExecute(() -> stack.forEach(CraftEntity::discard)).thenSucceed();
    }

    private static CraftEntity plankSquare(GameTestHelper test, boolean hole) {
        for (int x = 2; x <= 8; x++) {
            for (int z = 2; z <= 8; z++) test.setBlock(x, 1, z, Blocks.STONE);
        }
        for (int x = 4; x <= 6; x++) {
            for (int z = 4; z <= 6; z++) test.setBlock(x, 2, z, hole && x == 5 && z == 5 ? Blocks.AIR : Blocks.OAK_PLANKS);
        }
        return assembleWithTool(test, editor(test.getLevel()), new BlockPos(4, 2, 4), new BlockPos(6, 2, 6));
    }

    public static void thinBlockLandsOnItsOwnShape(GameTestHelper test) {
        for (int x = 2; x <= 8; x++) {
            for (int z = 2; z <= 8; z++) test.setBlock(x, 1, z, Blocks.STONE);
        }
        BlockPos drop = new BlockPos(5, 6, 5);
        test.setBlock(drop, Blocks.CARPET.pick(net.minecraft.world.item.DyeColor.WHITE));
        CraftEntity craft = assembleWithTool(test, editor(test.getLevel()), drop, drop);
        double expectedCenter = test.absolutePos(new BlockPos(5, 1, 5)).getY() + 1 + 0.5;
        test.startSequence().thenWaitUntil(() ->
                test.assertTrue(Math.abs(craft.getY() - expectedCenter) < 0.04 && craft.speed() < 0.2,
                        "A carpet collided as a full block instead of a thin plate")
        ).thenExecute(craft::discard).thenSucceed();
    }

    public static void woodFloatsInMinecraftWater(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        for (int z = 1; z <= 9; z++) {
            for (int x = 1; x <= 9; x++) {
                test.setBlock(x, 1, z, Blocks.STONE);
                for (int y = 2; y <= 4; y++) {
                    test.setBlock(x, y, z, x == 1 || x == 9 || z == 1 || z == 9 ? Blocks.STONE : Blocks.WATER);
                }
            }
        }
        BlockPos drop = new BlockPos(5, 7, 5);
        test.setBlock(drop, Blocks.OAK_PLANKS);
        CraftEntity craft = assembleWithTool(test, editor(level), drop, drop);
        double surface = test.absolutePos(new BlockPos(5, 4, 5)).getY() + 8.0 / 9.0;
        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(Math.abs(craft.getY() - surface) < 0.16 && craft.speed() < 0.12,
                    "A 480 kg/m³ block did not float half-submerged");
        }).thenExecute(craft::discard).thenSucceed();
    }

    private static ServerPlayer editor(ServerLevel level) {
        return new FakePlayer(level, new GameProfile(UUID.randomUUID(), "AerolithTest"));
    }

    private static CraftEntity assembleWithTool(GameTestHelper test, ServerPlayer player, BlockPos a, BlockPos b) {
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(Aerolith.ASSEMBLER.get()));
        player.setShiftKeyDown(false);
        useTool(player, test.absolutePos(a));
        player.setShiftKeyDown(true);
        useTool(player, test.absolutePos(b));
        player.setShiftKeyDown(false);
        var crafts = test.getLevel().getEntities(Aerolith.CRAFT.get(),
                new net.minecraft.world.phys.AABB(test.absolutePos(a)).inflate(3), craft -> craft.canEdit(player));
        test.assertTrue(crafts.size() == 1, "Assembler item did not produce exactly one craft");
        return crafts.getFirst();
    }

    private static void useTool(ServerPlayer player, BlockPos pos) {
        InteractionHand main = InteractionHand.MAIN_HAND;
        player.gameMode.useItemOn(player, player.level(), player.getMainHandItem(), main,
                new BlockHitResult(Vec3.atCenterOf(pos), Direction.UP, pos, false));
    }

    public static void sparseDiagonalHasNoSealedAir(GameTestHelper test) {
        var stone = Blocks.STONE.defaultBlockState();
        List<CraftBlock> blocks = new ArrayList<>();
        for (int i = -PlotGrid.REACH; i <= PlotGrid.REACH; i++) {
            blocks.add(new CraftBlock(new BlockPos(i, i, i), stone));
        }
        test.assertTrue(Hull.connected(blocks), "Corner-adjacent blocks must form one craft");
        test.assertTrue(new Hull(blocks).cavityVolume == 0.0, "Empty space around a sparse hull does not displace water");
        test.succeed();
    }

    public static void sealedAirCavityFloatsHeavyHullAndBreachingSinksIt(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        for (int z = 0; z <= 10; z++) {
            for (int x = 0; x <= 10; x++) {
                test.setBlock(x, 1, z, Blocks.STONE);
                for (int y = 2; y <= 8; y++) {
                    test.setBlock(x, y, z, x == 0 || x == 10 || z == 0 || z == 10 ? Blocks.STONE : Blocks.WATER);
                }
            }
        }
        // 7x6x7 sealed dirt shell (1350 kg/m³): 194 solid blocks (261.9 t) + 5x4x5 (100 m³) sealed air cavity = 294 t max displacement.
        var blocks = new java.util.HashMap<BlockPos, BlockState>();
        BlockState dirt = Blocks.DIRT.defaultBlockState();
        for (int x = -3; x <= 3; x++) {
            for (int y = -3; y <= 2; y++) {
                for (int z = -3; z <= 3; z++) {
                    if (Math.abs(x) < 3 && y > -3 && y < 2 && Math.abs(z) < 3) continue;
                    blocks.put(new BlockPos(x, y, z), dirt);
                }
            }
        }
        Vec3 spawn = Vec3.atCenterOf(test.absolutePos(new BlockPos(5, 8, 5)));
        var handle = dev.aerolith.api.AerolithApi.createFromBlocks(level, blocks, spawn, UUID.randomUUID()).orElseThrow();
        test.assertTrue(Math.abs(handle.sealedCavityVolume() - 100.0) < 1.0e-6,
                "Expected 100 m³ sealed interior cavity, got " + handle.sealedCavityVolume());
        test.assertTrue(handle.entity().hull().cavities.length == 6,
                "Expected 1 greedy-merged cavity box, got " + handle.entity().hull().cavities.length / 6);

        double floorRestingY = test.absolutePos(new BlockPos(5, 1, 5)).getY() + 1.0 + 3.5;
        boolean[] breached = {false};
        double[] floatingY = {0.0};
        test.startSequence().thenWaitUntil(() -> {
            if (!breached[0]) {
                test.assertTrue(handle.position().y < spawn.y - 0.5
                                && handle.speed() < 0.18
                                && handle.position().y > floorRestingY + 1.0,
                        "Sealed heavy hull did not settle floating above floor: y=" + handle.position().y
                                + ", speed=" + handle.speed() + ", floor=" + floorRestingY);
                floatingY[0] = handle.position().y;
            }
        }).thenExecute(() -> {
            breached[0] = true;
            test.assertTrue(handle.setBlock(new BlockPos(0, 2, 0), Blocks.AIR.defaultBlockState()),
                    "Failed to breach top of hull via API");
            test.assertTrue(handle.sealedCavityVolume() == 0.0,
                    "Breached hull still reported sealed cavity volume: " + handle.sealedCavityVolume());
        }).thenWaitUntil(() -> {
            test.assertTrue(handle.position().y < floatingY[0] - 0.8 && Math.abs(handle.position().y - floorRestingY) < 0.35
                    && handle.speed() < 0.25,
                    "Breached hull did not sink to pool floor: y=" + handle.position().y + ", floor=" + floorRestingY);
        }).thenExecute(() -> handle.entity().discard()).thenSucceed();
    }

    public static void developerApiAssemblesControlsAerodynamicsAndFiresEvents(GameTestHelper test) {
        ServerLevel level = test.getLevel();
        test.assertTrue(Math.abs(dev.aerolith.api.AerolithMaterials.getDensity(Blocks.BAMBOO_PLANKS.defaultBlockState()) - 380.0) < 1.0e-6,
                "Bamboo planks density mismatch");
        test.assertTrue(Math.abs(dev.aerolith.api.AerolithMaterials.getDensity(Blocks.NETHERITE_BLOCK.defaultBlockState()) - 22400.0) < 1.0e-6,
                "Netherite block density mismatch");
        test.assertTrue(!dev.aerolith.api.AerolithMaterials.sealsCavity(Blocks.OAK_LEAVES.defaultBlockState()),
                "Leaves must not seal air cavities");
        Vec3 origin = Vec3.atCenterOf(test.absolutePos(new BlockPos(5, 25, 5)));
        test.assertTrue(dev.aerolith.api.AerolithApi.createFromBlocks(level,
                Map.of(BlockPos.ZERO, Blocks.TORCH.defaultBlockState()), origin, null).isEmpty(),
                "A craft without a solid shape must be refused without stopping physics");
        test.assertFalse(PlotGrid.validOffset(new BlockPos(Integer.MIN_VALUE, 0, 0)), "An overflowed offset is not in the plot");

        var storage = dev.aerolith.api.AerolithApi.createFromBlocks(level,
                Map.of(BlockPos.ZERO, Blocks.CHEST.defaultBlockState()), origin, null).orElseThrow();
        try {
            BlockPos slot = storage.entity().plotOrigin();
            var plot = storage.entity().plotLevel();
            var chest = (ChestBlockEntity) plot.getBlockEntity(slot);
            chest.setItem(0, new ItemStack(Items.DIAMOND, 4));
            test.assertFalse(storage.setBlock(BlockPos.ZERO, chest.getBlockState()), "The same state is not a block edit");
            test.assertTrue(plot.getBlockEntity(slot) == chest && chest.getItem(0).getCount() == 4,
                    "A no-op API edit cleared the chest inventory");
        } finally {
            storage.entity().discard();
        }

        dev.aerolith.api.AerolithMaterials.registerBlock(Blocks.PURPUR_PILLAR,
                dev.aerolith.api.BlockPhysicsProperties.builder()
                        .density(200.0)
                        .surfacePreset(dev.aerolith.api.SurfacePreset.METAL)
                        .sealsCavity(false)
                        .aerodynamicSurface(dev.aerolith.api.SurfaceBehavior.FOIL, new Vec3(0, 1, 0), 2.0, true)
                        .build());
        dev.aerolith.api.AerolithMaterials.registerBlock(Blocks.PURPUR_BLOCK,
                dev.aerolith.api.BlockPhysicsProperties.builder()
                        .density(600.0)
                        .aerodynamicSurface(dev.aerolith.api.SurfaceBehavior.THRUST, new Vec3(0, 0, 1), 12000.0, false)
                        .build());

        UUID owner = UUID.randomUUID();
        ServerPlayer actor = new FakePlayer(level, new GameProfile(owner, "AerolithApiTest"));
        int[] assembledCount = {0};
        int[] vetoCount = {0};
        int[] stepCalls = {0};
        java.util.function.Consumer<dev.aerolith.api.AerolithEvents.CraftAssembledEvent> onAssembled = e -> {
            if (owner.equals(e.craft().owner())) assembledCount[0]++;
        };
        java.util.function.Consumer<dev.aerolith.api.AerolithEvents.CraftDisassembleEvent> vetoDisassemble = e -> {
            if (owner.equals(e.craft().owner())) {
                vetoCount[0]++;
                e.setCanceled(true);
            }
        };
        dev.aerolith.api.AerolithEvents.StepListener stepListener = lvl -> {
            if (lvl == level && lvl.getServer().isSameThread()) stepCalls[0]++;
        };
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(onAssembled);
        net.neoforged.neoforge.common.NeoForge.EVENT_BUS.addListener(vetoDisassemble);
        dev.aerolith.api.AerolithEvents.addPostStepListener(stepListener);
        Runnable unregister = () -> {
            net.neoforged.neoforge.common.NeoForge.EVENT_BUS.unregister(onAssembled);
            net.neoforged.neoforge.common.NeoForge.EVENT_BUS.unregister(vetoDisassemble);
            dev.aerolith.api.AerolithEvents.removePostStepListener(stepListener);
        };
        try {
            var blocks = Map.of(
                    BlockPos.ZERO, Blocks.PURPUR_BLOCK.defaultBlockState(),
                    BlockPos.ZERO.east(), Blocks.PURPUR_PILLAR.defaultBlockState(),
                    BlockPos.ZERO.west(), Blocks.PURPUR_PILLAR.defaultBlockState()
            );
            var handle = dev.aerolith.api.AerolithApi.createFromBlocks(level, blocks, origin, owner).orElseThrow();
            test.assertTrue(assembledCount[0] == 1, "CraftAssembledEvent did not fire");
            test.assertTrue(Math.abs(handle.mass() - 1000.0) < 1.0e-6, "Unexpected custom craft mass: " + handle.mass());
            test.assertTrue(!dev.aerolith.api.AerolithApi.getCraftsInBox(level, new AABB(origin, origin).inflate(2)).isEmpty(),
                    "Spatial API query missed craft");
            var ray = dev.aerolith.api.AerolithApi.raycast(level, origin.add(0, 3, 0), new Vec3(0, -1, 0), 6, false);
            test.assertTrue(ray.isPresent() && ray.get().craft().id() == handle.id(), "API raycast missed craft");
            test.assertTrue(!dev.aerolith.api.AerolithApi.disassemble(level, handle, actor) && vetoCount[0] == 1,
                    "Canceled CraftDisassembleEvent did not stop disassembly");
            test.assertTrue(handle.setThrottle(1.0) && handle.setControls(0.0, 0.0, 0.0) && handle.setFlaps(0.0),
                    "Setting API flight controls failed");
            test.startSequence().thenWaitUntil(() -> {
                test.assertTrue(stepCalls[0] >= 10, "PostStepListener was not invoked on the server thread: " + stepCalls[0]);
                test.assertTrue(handle.linearVelocity().z > 5.0,
                        "Custom thruster block did not propel craft forward along +Z: v=" + handle.linearVelocity());
            }).thenExecute(() -> {
                handle.entity().discard();
                unregister.run();
            }).thenSucceed();
        } catch (RuntimeException | Error failure) {
            unregister.run();
            throw failure;
        }
    }
}
