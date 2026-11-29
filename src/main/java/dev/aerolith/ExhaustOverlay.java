package dev.aerolith;

import java.util.Locale;

import dev.aerolith.api.ExhaustVisual;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.util.context.ContextKey;
import net.minecraft.world.phys.Vec3;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ExtractLevelRenderStateEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import org.joml.Vector3f;

@EventBusSubscriber(modid = Aerolith.ID, value = Dist.CLIENT)
final class ExhaustOverlay {
    private static final ContextKey<ExhaustVisual> RENDER_KEY = new ContextKey<>(ExhaustTelemetry.Frame.TYPE.id());
    private static boolean enabled = true;
    private static ClientLevel level;
    private static long expiry;
    private static ExhaustVisual frame;
    private static Component text;

    private ExhaustOverlay() {}

    @SubscribeEvent
    public static void commands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("aerolith").then(Commands.literal("exhaust")
                .then(Commands.literal("on").executes(context -> toggle(true)))
                .then(Commands.literal("off").executes(context -> toggle(false)))));
    }

    private static int toggle(boolean show) {
        enabled = show;
        return 1;
    }

    static void receive(ExhaustTelemetry.Frame sample) {
        level = Minecraft.getInstance().level;
        if (level == null) return;
        expiry = level.getGameTime() + 16;
        frame = sample.visual();
        String status = frame.status().name().toLowerCase(Locale.ROOT);
        text = Component.translatable("message.aerolith.exhaust_hud",
                String.format(Locale.ROOT, "%.1f", sample.force()), String.format(Locale.ROOT, "%.1f", sample.watts() / 1_000),
                sample.lines().stream().filter(ray -> ray.deflections() != 0 && ray.hit()).count(),
                Component.translatable("message.aerolith.exhaust_" + status));
    }

    static ExhaustVisual latest() {
        return fresh(Minecraft.getInstance().level) ? frame : null;
    }

    private static boolean fresh(ClientLevel current) {
        return current != null && current == level && frame != null && current.getGameTime() < expiry;
    }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        if (level != null && (Minecraft.getInstance().level != level || level.getGameTime() >= expiry)) {
            level = null;
            frame = null;
            text = null;
        }
    }

    @SubscribeEvent
    public static void extract(ExtractLevelRenderStateEvent event) {
        if (enabled && fresh(event.getLevel())) event.getRenderState().setRenderData(RENDER_KEY, frame);
    }

    @SubscribeEvent
    public static void submit(SubmitCustomGeometryEvent event) {
        var sample = event.getLevelRenderState().getRenderData(RENDER_KEY);
        if (sample == null || sample.lines().isEmpty()) return;
        Vec3 camera = event.getLevelRenderState().cameraRenderState.pos;
        event.getSubmitNodeCollector().submitCustomGeometry(event.getPoseStack(), RenderTypes.linesTranslucentNoDepthWrite(), (pose, out) -> {
            var position = new Vector3f();
            var normal = new Vector3f();
            for (var ray : sample.lines()) {
                Vec3 from = ray.start().subtract(camera), to = ray.end().subtract(camera);
                if (to.distanceToSqr(from) < 1e-12) continue;
                double heat = Math.clamp((ray.temperatureKelvinAtEnd() - 293.15) / 1500, 0, 1);
                int opacity = 25 + (int) (110 * heat);
                int start = (ray.deflections() == 0 ? 0x00FDF6AF : 0x00D884FF) | (opacity << 24);
                int end = (ray.deflections() == 0 ? (ray.hit() && heat > 0 ? 0x00FFAD54 : 0x0053CBED) : 0x00DD80FF)
                        | ((ray.hit() ? opacity : opacity / 2) << 24);
                AirflowStreamlines.line(out, pose, position, normal, from, to, start, end, 1.25f);
            }
            for (var hot : sample.hotspots()) {
                Vec3 n = hot.normal(), at = hot.at().subtract(camera).add(n.scale(.012));
                Vec3 u = n.cross(Math.abs(n.y) < .9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0)).normalize().scale(.24);
                Vec3 v = n.cross(u);
                double brightness = Math.min(1, Math.log1p(hot.watts() / 100) / Math.log1p(100_000));
                int color = 0x00FF0000 | (int) (64 + 191 * brightness) << 24
                        | (int) (20 + 235 * brightness) << 8 | (int) (210 * brightness * brightness);
                Vec3 a = at.add(u).add(v), b = at.subtract(u).add(v);
                Vec3 c = at.subtract(u).subtract(v), d = at.add(u).subtract(v);
                AirflowStreamlines.line(out, pose, position, normal, a, b, color, color, 3);
                AirflowStreamlines.line(out, pose, position, normal, b, c, color, color, 3);
                AirflowStreamlines.line(out, pose, position, normal, c, d, color, color, 3);
                AirflowStreamlines.line(out, pose, position, normal, d, a, color, color, 3);
                AirflowStreamlines.line(out, pose, position, normal, a, c, color, color, 2);
                AirflowStreamlines.line(out, pose, position, normal, b, d, color, color, 2);
            }
        });
    }

    @SubscribeEvent
    public static void hud(RenderGuiEvent.Post event) {
        var client = Minecraft.getInstance();
        if (!enabled || !fresh(client.level) || client.gui.hud.isHidden()) return;
        var gui = event.getGuiGraphics();
        var legend = Component.translatable("message.aerolith.exhaust_legend");
        gui.fill(8, 31, 22 + Math.max(client.font.width(text), client.font.width(legend)), 61, 0xD0111C27);
        gui.text(client.font, text, 15, 37, 0xFFFFD19A, false);
        gui.text(client.font, legend, 15, 49, 0xFFE4B2FF, false);
    }
}
