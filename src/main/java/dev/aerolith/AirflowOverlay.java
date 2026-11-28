package dev.aerolith;

import java.util.List;
import java.util.Locale;

import javax.annotation.Nullable;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.joml.Quaternionf;

@EventBusSubscriber(modid = Aerolith.ID, value = Dist.CLIENT)
final class AirflowOverlay {
    private static final int STALE_AFTER = 20;
    private static final double MIN_FLOW = 0.05;
    private enum Mode { OFF, STREAMLINES, LOADS }
    private static Mode mode = Mode.OFF;
    private static ClientLevel level;
    private static CraftEntity target;
    private static AirflowTelemetry.Sample sample;
    private static int ticks, nextFocus, nextRequest, lastSample;
    private static Vec3 previousFlow = Vec3.ZERO, flow = Vec3.ZERO;
    private static double previousPhase, phase;
    private static Hull drawnHull;
    private static Vec3 drawnDirection = Vec3.ZERO;
    private static AirflowStreamlines streamlines;
    private static Component readout;

    private AirflowOverlay() {}

    @SubscribeEvent
    public static void registerCommands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("aerolith").then(Commands.literal("airflow")
                .executes(context -> toggle(context.getSource(), mode == Mode.OFF ? Mode.STREAMLINES : Mode.OFF))
                .then(Commands.literal("on").executes(context -> toggle(context.getSource(), Mode.STREAMLINES)))
                .then(Commands.literal("loads").executes(context -> toggle(context.getSource(), Mode.LOADS)))
                .then(Commands.literal("off").executes(context -> toggle(context.getSource(), Mode.OFF)))));
    }

    private static int toggle(CommandSourceStack source, Mode selected) {
        mode = selected;
        resetTarget();
        nextFocus = ticks;
        readout = null;
        source.sendSuccess(() -> Component.translatable(switch (selected) {
            case OFF -> "message.aerolith.airflow_off";
            case STREAMLINES -> "message.aerolith.airflow_on";
            case LOADS -> "message.aerolith.airflow_loads";
        }), false);
        return 1;
    }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        Minecraft client = Minecraft.getInstance();
        if (client.level != level) {
            level = client.level;
            resetTarget();
            nextFocus = ticks;
            readout = null;
        }
        if (mode == Mode.OFF || level == null || client.player == null) return;
        ticks++;
        var connection = client.getConnection();
        if (connection == null || !connection.hasChannel(AirflowTelemetry.Request.TYPE)
                || !connection.hasChannel(AirflowTelemetry.Sample.TYPE)) {
            readout = Component.translatable("hud.aerolith.airflow_unavailable");
            return;
        }

        if (ticks >= nextFocus || (target != null && target.isRemoved())) {
            CraftEntity focus = focus(client.player);
            if (focus != target) {
                resetTarget();
                target = focus;
            }
            nextFocus = ticks + AirflowTelemetry.SAMPLE_INTERVAL;
        }
        if (target == null) {
            readout = Component.translatable("hud.aerolith.airflow_no_craft");
            return;
        }
        if (ticks >= nextRequest) {
            ClientPacketDistributor.sendToServer(new AirflowTelemetry.Request(target.getId(), mode == Mode.LOADS));
            nextRequest = ticks + AirflowTelemetry.SAMPLE_INTERVAL;
        }
        if (sample == null || ticks - lastSample > STALE_AFTER) {
            readout = Component.translatable("hud.aerolith.airflow_waiting");
            return;
        }
        previousFlow = flow;
        flow = flow.lerp(sample.flow(), 0.48);
        double speed = flow.length();
        previousPhase = phase;
        phase += Math.min(0.09, Math.log1p(speed) * 0.012);
        readout = sample.density() == 0
                ? Component.translatable("hud.aerolith.airflow_vacuum")
                : mode == Mode.LOADS ? Component.translatable("hud.aerolith.airflow_loads",
                        String.format(Locale.ROOT, "%.1f", peakForce(sample.loads())))
                : Component.translatable("hud.aerolith.airflow_readout",
                        String.format(Locale.ROOT, "%.1f", speed), String.format(Locale.ROOT, "%.3f", sample.density()));
    }

    private static void resetTarget() {
        target = null;
        sample = null;
        nextRequest = ticks;
        flow = previousFlow = Vec3.ZERO;
        phase = previousPhase = 0;
        drawnHull = null;
        streamlines = null;
    }

    @Nullable
    private static CraftEntity focus(LocalPlayer player) {
        if (player.getRootVehicle() instanceof CraftEntity craft && !craft.isRemoved() && craft.hull() != null) return craft;
        Vec3 eye = player.getEyePosition();
        double range = AirflowTelemetry.RANGE;
        var aimed = CraftEditing.nearest(level, eye, player.getViewVector(1), range, 1);
        if (aimed != null) return aimed.craft();

        CraftSections sections = HullCollisions.sectionsIfPresent(level);
        if (sections == null) return null;
        CraftEntity[] nearest = {null};
        double[] distance = {range * range};
        sections.forEachNear(AABB.ofSize(eye, range * 2, range * 2, range * 2), craft -> {
            if (craft.isRemoved() || craft.hull() == null) return;
            double squared = craft.getBoundingBox().distanceToSqr(eye);
            if (squared < distance[0]) {
                nearest[0] = craft;
                distance[0] = squared;
            }
        });
        return nearest[0];
    }

    static void receive(AirflowTelemetry.Sample update) {
        if (mode == Mode.OFF || target == null || target.getId() != update.craft()
                || !Double.isFinite(update.flow().lengthSqr()) || !Double.isFinite(update.density()) || update.density() < 0) return;
        for (var load : update.loads()) {
            if (!load.point().isFinite() || load.point().lengthSqr() > 3 * 1024.0 * 1024.0
                    || !Double.isFinite(load.force().lengthSqr()) || load.force().lengthSqr() <= 0) return;
        }
        sample = update;
        lastSample = ticks;
    }

    static boolean isActive(CraftEntity craft) {
        return mode != Mode.OFF && craft == target && sample != null && ticks - lastSample <= STALE_AFTER
                && sample.density() > 0 && !Minecraft.getInstance().gui.hud.isHidden();
    }

    static List<AirflowTelemetry.Load> loads(CraftEntity craft) {
        return mode == Mode.LOADS && isActive(craft) ? sample.loads() : List.of();
    }

    static double peakForce(List<AirflowTelemetry.Load> loads) {
        double peakSquared = 0;
        for (var load : loads) peakSquared = Math.max(peakSquared, load.force().lengthSqr());
        return Math.sqrt(peakSquared);
    }

    @Nullable
    static AirflowStreamlines.Frame frame(CraftEntity craft, Quaternionf orientation, float partialTick) {
        if (mode != Mode.STREAMLINES || !isActive(craft) || craft.hull() == null || sample.density() <= 1.0e-6) return null;
        Vec3 air = previousFlow.lerp(flow, partialTick);
        double speed = air.length();
        if (speed < MIN_FLOW) return null;
        Vec3 direction = Hull.rotate(new Quaternionf(orientation).conjugate(), air.scale(1 / speed)).normalize();
        Hull hull = craft.hull();
        if (streamlines == null || hull != drawnHull || direction.dot(drawnDirection) < 0.99985) {
            streamlines = AirflowStreamlines.around(hull.localBounds, direction);
            drawnHull = hull;
            drawnDirection = direction;
        }
        float opacity = (float) (Mth.clamp(Math.sqrt(sample.density() / 1.225), 0.12, 1) * Math.min(speed / 1.5, 1));
        return new AirflowStreamlines.Frame(streamlines, Mth.lerp(partialTick, previousPhase, phase), opacity);
    }

    @SubscribeEvent
    public static void hud(RenderGuiEvent.Post event) {
        var client = Minecraft.getInstance();
        if (mode == Mode.OFF || readout == null || client.gui.hud.isHidden()) return;
        var gui = event.getGuiGraphics();
        int width = client.font.width(readout);
        gui.fill(8, 8, 22 + width, 27, 0xD0111C27);
        gui.fill(8, 8, 10, 27, 0xFF54CDEB);
        gui.text(client.font, readout, 15, 14, 0xFFE7F6FA, false);
    }
}
