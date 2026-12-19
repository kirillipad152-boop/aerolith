package dev.aerolith;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.Consumer;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.FunctionGameTestInstance;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.TestData;
import net.minecraft.gametest.framework.TestEnvironmentDefinition;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Rotation;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.event.RegisterGameTestsEvent;
import net.neoforged.neoforge.registries.DeferredRegister;

final class GameTests {
    private static final DeferredRegister<Consumer<GameTestHelper>> FUNCTIONS = DeferredRegister.create(Registries.TEST_FUNCTION, Aerolith.ID);
    private static final List<Test> TESTS = new ArrayList<>();
    private static final Identifier PAD = Identifier.fromNamespaceAndPath(Aerolith.ID, "test_pad");
    /** The tests build well outside their 12-metre template; this keeps the next test's area out of reach of the last one's. */
    private static final int PADDING = 40;
    private record Test(ResourceKey<Consumer<GameTestHelper>> function, String batch, int ticks, boolean sky) {}

    static void register(IEventBus bus) {
        add("assemblelandsaveanddock", "default", 120, false, AerolithGameTests::assembleLandSaveAndDock);
        add("storagekeepsitsitemsthroughassemblinganddocking", "default", 100, false, AerolithGameTests::storageKeepsItsItemsThroughAssemblingAndDocking);
        add("partialhullvolumegeometryandmaterials", "default", 100, false, AerolithGameTests::partialHullVolumeGeometryAndMaterials);
        add("commonmaterialshavedensity", "default", 100, false, AerolithGameTests::commonMaterialsHaveDensity);
        add("fencesreconnectwhenassembledanddocked", "default", 100, false, AerolithGameTests::fencesReconnectWhenAssembledAndDocked);
        add("stonewallsuselowarmsofftheworldandreconnectondocking", "default", 100, false, AerolithGameTests::stoneWallsUseLowArmsOffTheWorldAndReconnectOnDocking);
        add("blocksmeetingatanedgestayonecraft", "default", 100, false, AerolithGameTests::blocksMeetingAtAnEdgeStayOneCraft);
        add("faceadjacentcellsstayonecraftwithoutshapecontact", "default", 100, false, AerolithGameTests::faceAdjacentCellsStayOneCraftWithoutShapeContact);
        add("openinggatekeepsthecraftanditsmass", "default", 100, false, AerolithGameTests::openingGateKeepsTheCraftAndItsMass);
        add("craftlandsatvisiblefenceheight", "default", 160, false, AerolithGameTests::craftLandsAtVisibleFenceHeight);
        add("itemrestsonsoliddeck", "default", 160, false, AerolithGameTests::itemRestsOnSolidDeck);
        add("itemfallsthroughhullgap", "default", 160, false, AerolithGameTests::itemFallsThroughHullGap);
        add("brokenmiddlesplitscraftintotwobodieswithsamemomentum", "default", 60, false, AerolithGameTests::brokenMiddleSplitsCraftIntoTwoBodiesWithSameMomentum);
        add("playerplacesandbreaksblockswiththecrosshair", "default", 60, false, AerolithGameTests::playerPlacesAndBreaksBlocksWithTheCrosshair);
        add("fragmentsofaspinningfallingcraftstayabovethefloor", "default", 200, false, AerolithGameTests::fragmentsOfASpinningFallingCraftStayAboveTheFloor);
        add("uniformblocksmergeintofewcolliderswiththesamemass", "default", 100, false, AerolithGameTests::uniformBlocksMergeIntoFewCollidersWithTheSameMass);
        add("serveracceptstheclientsblockchoicewhenitsownraymisses", "default", 60, false, AerolithGameTests::serverAcceptsTheClientsBlockChoiceWhenItsOwnRayMisses);
        add("creativeplayersbreakablockwithonehit", "default", 60, false, AerolithGameTests::creativePlayersBreakABlockWithOneHit);
        add("thefarendofalongcraftcanbeaimedat", "default", 100, false, AerolithGameTests::theFarEndOfALongCraftCanBeAimedAt);
        add("atiltedblockinapitishitfromabove", "default", 100, false, AerolithGameTests::aTiltedBlockInAPitIsHitFromAbove);
        add("acraftdroppedontoanotheronedoesnotbounce", "default", 200, false, AerolithGameTests::aCraftDroppedOntoAnotherOneDoesNotBounce);
        add("blocksofacraftrunvanillaticks", "default", 400, false, AerolithGameTests::blocksOfACraftRunVanillaTicks);
        add("towstaffmovesacraftonlywhileheldincreative", "default", 100, false, AerolithGameTests::towStaffMovesACraftOnlyWhileHeldInCreative);
        add("towstaffpinstheheldcraftwithoutlosingitscollisions", "default", 140, false, AerolithGameTests::towStaffPinsTheHeldCraftWithoutLosingItsCollisions);
        add("towstaffadjustsdistanceandrotates", "default", 100, false, AerolithGameTests::towStaffAdjustsDistanceAndRotates);
        add("towstaffkeepsupwithafastcursor", "default", 100, false, AerolithGameTests::towStaffKeepsUpWithAFastCursor);
        add("littntappearsonthedeckanddamagesitscraft", "default", 100, false, AerolithGameTests::litTntAppearsOnTheDeckAndDamagesItsCraft);
        add("waterpouredintoacraftflowsandstaysinit", "default", 300, false, AerolithGameTests::waterPouredIntoACraftFlowsAndStaysInIt);
        add("waterneverleavestheboxofacraft", "default", 400, false, AerolithGameTests::waterNeverLeavesTheBoxOfACraft);
        add("entitiesswiminthewaterofacraft", "default", 200, false, AerolithGameTests::entitiesSwimInTheWaterOfACraft);
        add("widecraftfallsnearthebottomoftheworld", "aerolith_height_limit", 80, false, AerolithGameTests::wideCraftFallsNearTheBottomOfTheWorld);
        add("craftsfallfromanyheightandarenottakenbythevoid", "aerolith_height_limit", 200, false, AerolithGameTests::craftsFallFromAnyHeightAndAreNotTakenByTheVoid);
        add("enginebenchmark", "aerolith_bench", 4000, false, AerolithGameTests::engineBenchmark);
        add("breakingachestofacraftspillsitscontentsintotheworld", "default", 100, false, AerolithGameTests::breakingAChestOfACraftSpillsItsContentsIntoTheWorld);
        add("craftssavedbeforeplotstoragemoveintoaplot", "default", 100, false, AerolithGameTests::craftsSavedBeforePlotStorageMoveIntoAPlot);
        add("spawncommandmakesasmanycraftsofthatsize", "aerolith_spawn", 200, false, AerolithGameTests::spawnCommandMakesAsManyCraftsOfThatSize);
        add("boundsofaturnedcrafttouchitscorners", "default", 100, false, AerolithGameTests::boundsOfATurnedCraftTouchItsCorners);
        add("firstimpulsecannotcrossanunclaimedterraintile", "default", 100, false, AerolithGameTests::firstImpulseCannotCrossAnUnclaimedTerrainTile);
        add("placingaboveaplotsectionupdatesthehullimmediately", "default", 100, false, AerolithGameTests::placingAboveAPlotSectionUpdatesTheHullImmediately);
        add("earlyplotlookuppreservessavedchestbutnotdiscardedchest", "default", 100, false, AerolithGameTests::earlyPlotLookupPreservesSavedChestButNotDiscardedChest);
        add("entityspawningitemsarenotspentonacraft", "default", 100, false, AerolithGameTests::entitySpawningItemsAreNotSpentOnACraft);
        add("everyblockwithashapecanbeaimedatonacraft", "default", 100, false, AerolithGameTests::everyBlockWithAShapeCanBeAimedAtOnACraft);
        add("everysupportedblockstatecanbepickedfromeveryside", "default", 100, false, AerolithGameTests::everySupportedBlockStateCanBePickedFromEverySide);
        add("assemblinginsideanothercraftisrefused", "default", 60, false, AerolithGameTests::assemblingInsideAnotherCraftIsRefused);
        add("creatureondeckcountsasload", "default", 100, false, AerolithGameTests::creatureOnDeckCountsAsLoad);
        add("goldraftsstayonanoakraftwithoutjitter", "aerolith_heavy_stack", 230, false, AerolithGameTests::goldRaftsStayOnAnOakRaftWithoutJitter);
        add("thinblocklandsonitsownshape", "default", 120, false, AerolithGameTests::thinBlockLandsOnItsOwnShape);
        add("woodfloatsinminecraftwater", "default", 240, false, AerolithGameTests::woodFloatsInMinecraftWater);
        add("rotatedcontactandsliderespectterrain", "default", 100, false, HullCollisionGameTests::rotatedContactAndSlideRespectTerrain);
        add("crossaxesandhullopeningsstayempty", "default", 100, false, HullCollisionGameTests::crossAxesAndHullOpeningsStayEmpty);
        add("placementseesbothsidesofacolumnandtrackshullchanges", "default", 100, false, HullCollisionGameTests::placementSeesBothSidesOfAColumnAndTracksHullChanges);
        add("trackingkeepscraftresourcesoutsidechunks", "default", 100, false, CraftTrackingGameTests::trackingKeepsCraftResourcesOutsideChunks);
        add("crafttransferswithcargoandseatedplayer", "aerolith_transfer", 100, false, CraftTransferGameTests::transfersWithCargoAndSeatedPlayer);
        add("craftrelocateswithredstoneandrider", "aerolith_relocate", 100, false, CraftTransferGameTests::relocatesWithRedstoneAndRider);
        add("relocateheldblock", "aerolith_relocate", 100, false, AerolithGameTests::relocateHeldBlock);
        add("fastflightandplottickswithoutloadingchunks", "default", 160, false, CraftTrackingGameTests::fastFlightAndPlotTicksWithoutLoadingChunks);
        add("commandtestsflightthroughunloadedchunks", "aerolith_testflight", 150, false,
                CraftTrackingGameTests::commandTestsFlightThroughUnloadedChunks);
        add("flightenvironmentsupportsvacuumandplanetgravity", "aerolith_space", 120, false,
                CraftTrackingGameTests::flightEnvironmentSupportsVacuumAndPlanetGravity);
        add("craftssurviveaslowengineandaserverstall", "aerolith_slow", 600, false, CraftTrackingGameTests::craftsSurviveASlowEngineAndAServerStall);
        add("interpolatedboundsfollowrenderedpose", "default", 100, false, CraftTrackingGameTests::interpolatedBoundsFollowRenderedPose);
        add("slabsupportsandcarriesitems", "default", 100, false, HullCollisionGameTests::slabSupportsAndCarriesItems);
        add("fencekeepsvanillabarrierbutnoghostmassorselection", "default", 100, false, HullCollisionGameTests::fenceKeepsVanillaBarrierButNoGhostMassOrSelection);
        add("translatingsidepushesinsteadofpassingthrough", "default", 100, false, HullCollisionGameTests::translatingSidePushesInsteadOfPassingThrough);
        add("translatinghullpusheseveryentityinacrowd", "default", 100, false, HullCollisionGameTests::translatingHullPushesEveryEntityInACrowd);
        add("playercrouchesandpacketsrespectdeck", "default", 100, false, HullCollisionGameTests::playerCrouchesAndPacketsRespectDeck);
        add("creaturewalksupatilteddeckwithoutslidingback", "default", 100, false, HullCollisionGameTests::creatureWalksUpATiltedDeckWithoutSlidingBack);
        add("walkingplayerdoesnotloadortiltcraft", "default", 100, false, HullCollisionGameTests::walkingPlayerDoesNotLoadOrTiltCraft);
        add("creaturewalkingintoahullpushesit", "default", 100, false, HullCollisionGameTests::creatureWalkingIntoAHullPushesIt);
        add("fastrafpushesplayerswithouttunneling", "default", 100, false, FastRaftCollisionGameTests::fastRaftPushesPlayersWithoutTunneling);
        add("fastspinningraftbeyondoldstepcappushesplayer", "default", 100, false, FastRaftCollisionGameTests::fastSpinningRaftBeyondOldStepCapPushesPlayer);
        add("tiltedfastrafpushesgroundedplayerforward", "default", 100, false, FastRaftCollisionGameTests::tiltedFastRaftPushesGroundedPlayerForward);
        add("fastvacuumdeckwalksandrestoresitspassenger", "aerolith_vacuum_deck", 100, false,
                FastRaftCollisionGameTests::fastVacuumDeckWalksAndRestoresItsPassenger);
        add("physicsassemblerblockmakessetsrangeandunmakesacraft", "default", 300, false, PhysicsGameTests::physicsAssemblerBlockMakesSetsRangeAndUnmakesACraft);
        add("boxindexfindsexactlywhatascanfinds", "default", 100, false, PhysicsGameTests::boxIndexFindsExactlyWhatAScanFinds);
        add("terrainclaimvisitsonlychangedtiles", "default", 100, false, PhysicsGameTests::terrainClaimVisitsOnlyChangedTiles);
        add("raftwithredstoneassemblesanddocksback", "aerolith_redstone", 300, false, PhysicsGameTests::raftWithRedstoneAssemblesAndDocksBack);
        add("redstoneonacraftdoesnotrebuilditshull", "aerolith_redstone", 300, false, PhysicsGameTests::redstoneOnACraftDoesNotRebuildItsHull);
        add("blocksdroppedonaraftneversinkintoit", "default", 900, false, PhysicsGameTests::blocksDroppedOnARaftNeverSinkIntoIt);
        add("sealedaircavityfloatsheavyhullandbreachingsinksit", "default", 320, false, AerolithGameTests::sealedAirCavityFloatsHeavyHullAndBreachingSinksIt);
        add("sparsediagonalhasnosealedair", "default", 100, false, AerolithGameTests::sparseDiagonalHasNoSealedAir);
        add("developerapiassemblescontrolsaerodynamicsandfiresevents", "default", 120, false, AerolithGameTests::developerApiAssemblesControlsAerodynamicsAndFiresEvents);
        add("worldexhausthitsandablatesthefirstsurface", "aerolith_exhaust", 60, false, ExhaustGameTests::worldExhaust);
        add("exhaustseesremotehullswithoutloadingterrain", "aerolith_exhaust", 60, false, ExhaustGameTests::remoteCraftExhaust);
        add("deflectedexhaustheatsblocksaroundacorner", "aerolith_exhaust", 60, false, ExhaustGameTests::deflectedExhaust);
        add("exhaustheatspreadsandfallswithdistance", "aerolith_exhaust", 60, true, ExhaustGameTests::exhaustHeatFootprint);
        add("exhaustpushesplayersbutnotthroughwalls", "aerolith_exhaust", 60, false, ExhaustGameTests::exhaustPushesExposedPlayers);
        add("exhaustaffectsplayersbetweenflowaxes", "aerolith_exhaust_volume", 60, false, ExhaustGameTests::exhaustActsBetweenLines);
        add("exhaustrespondstoatmospheredensity", "aerolith_exhaust_density", 60, false, ExhaustGameTests::exhaustRespondsToAtmosphere);
        add("gasresolvedtrenchpushesshelteredcontrolunaffected", "aerolith_gas_pad", 160, false,
                GasGameTests::resolvedTrenchPushesOnlyExposedPlayer);
        add("gasroutedcorneropenswithdoor", "aerolith_gas_route", 300, false, GasRouteGameTests::opensWithDoor);
        add("gasoutletinsideblockstayssealed", "aerolith_gas_plug", 100, false, GasGameTests::solidTerrainAtMouthStaysSolid);
        add("gasventsaftershutdownwithoutstaleheat", "aerolith_gas_cooling", 180, false, GasLifecycleGameTests::stopCoolsWithoutReplayingLoads);
        add("localwinddrivesreportedcraft", "aerolith_local_wind", 160, false, WindGameTests::localWindDrivesCraft);
        add("windsampling", "aerolith_exhaust_density", 60, false, WindGameTests::windSampling);
        add("flighttelemetryacceptedstateandstaleness", "aerolith_flight_telemetry", 120, false,
                FlightTelemetryGameTests::acceptedStateAndStaleness);
        add("optinfloodingfollowswetbreachandrepair", "aerolith_flood", 120, false, FloodCompartmentGameTests::progressiveFlooding);
        add("addedmassmovesthecenterofmasswithoutrebuildingthehull", "aerolith_mass_1", 100, false, MassGameTests::addedMassMovesTheCenterOfMassWithoutRebuildingTheHull);
        add("theengineweighswhattheapisays", "aerolith_mass_2", 100, false, MassGameTests::theEngineWeighsWhatTheApiSays);
        add("everypointofamovingcraftkeepsitsvelocitywhenthemasschanges", "aerolith_mass_3", 100, false, MassGameTests::everyPointOfAMovingCraftKeepsItsVelocityWhenTheMassChanges);
        add("replacingalltheaddedmassisallornothing", "aerolith_mass_4", 100, false, MassGameTests::replacingAllTheAddedMassIsAllOrNothing);
        add("addedmassgoeswithitsblockwhenapiecebreaksoff", "aerolith_mass_5", 100, false, MassGameTests::addedMassGoesWithItsBlockWhenAPieceBreaksOff);
        add("addedmassissavedwiththecraft", "aerolith_mass_6", 100, false, MassGameTests::addedMassIsSavedWithTheCraft);
        add("changingthemasscostsmicroseconds", "aerolith_mass_7", 100, false, MassGameTests::changingTheMassCostsMicroseconds);
        add("stagepreservesrotatingmotionandcargo", "aerolith_stage", 80, false, CraftStagingGameTests::motionAndCargo);
        add("stagevetoesleaveitsplotintact", "aerolith_stage_refusal", 80, false, CraftStagingGameTests::refusal);
        add("dephysicalizerotatesandkeepsinventory", "aerolith_dephysicalize", 40, false,
                DephysicalizeGameTests::rotatedBlocksKeepTheirInventory);
        add("dephysicalizerejectsunsafeplacements", "aerolith_dephysicalize", 40, false,
                DephysicalizeGameTests::unsafeRestorationLeavesCraftAndWorldIntact);
        add("dephysicalizevetoisatomic", "aerolith_dephysicalize", 40, false,
                DephysicalizeGameTests::protectionVetoRollsBackStagedBlocksAndInventory);
        add("dephysicalizeoperatorcommand", "aerolith_dephysicalize", 40, false,
                DephysicalizeGameTests::operatorCommandRestoresParkedCraft);
        add("stagepreservesunpublishedvelocity", "aerolith_stage_refusal", 80, false, CraftStagingGameTests::immediateVelocity);
        add("mechanicalhingepivotsandstops", "aerolith_hinge", 160, false, ArticulationGameTests::limitedHinge);
        add("mechanicalsuspensiondeflectsandreturns", "aerolith_spring", 180, false, ArticulationGameTests::sprungGuide);
        add("dockingjointssharesmomentumandreleases", "aerolith_docking_momentum", 100, false, CraftDockingGameTests::jointsShareMomentumAndRelease);
        add("dockinglinksremovedonbodyrebuildanddiscard", "aerolith_docking_cleanup", 100, false, CraftDockingGameTests::removesLinksOnBodyReplacementAndDiscard);
        add("junocraftfullphysicslifecycle", "aerolith_juno_api", 100, false, JunoLifecycleGameTests::stagedDockedMeasuredAndRestored);
        add("prestepacceptsforceonlyforthesubmittedframe", "aerolith_pre_step", 160, false, PhysicsStepGameTests::exactStep);
        FUNCTIONS.register(bus);
        bus.addListener(GameTests::registerInstances);
    }

    private static void add(String name, String batch, int ticks, boolean sky, Consumer<GameTestHelper> test) {
        var function = FUNCTIONS.register(name, () -> test);
        TESTS.add(new Test(function.unwrapKey().orElseThrow(), batch, ticks, sky));
    }

    private static void registerInstances(RegisterGameTestsEvent event) {
        var environments = new HashMap<String, Holder<TestEnvironmentDefinition<?>>>();
        for (Test test : TESTS) {
            var environment = environments.computeIfAbsent(test.batch,
                    batch -> event.registerEnvironment(Identifier.fromNamespaceAndPath(Aerolith.ID, batch)));
            event.registerTest(test.function.identifier(), new FunctionGameTestInstance(test.function,
                    new TestData<>(environment, Level.OVERWORLD, PAD, test.ticks, 0, true, Rotation.NONE,
                            false, 1, 1, test.sky, PADDING)));
        }
    }
}
