package dev.aerolith;

import java.util.Locale;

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
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.ExtractLevelRenderStateEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.SubmitCustomGeometryEvent;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.joml.Vector3f;

/**
 * Shows what the gas simulation is doing, for anyone who turns it on with {@code /aerolith gas on}: a cross in every cell
 * with real overpressure (red) or underpressure (blue) or heat (yellow), the box of each simulated volume, a marker at
 * each nozzle's outlet (green, or red when it is covered), and a panel with the numbers.
 */
@EventBusSubscriber(modid = Aerolith.ID, value = Dist.CLIENT)
final class GasOverlay {
    private static final ContextKey<GasTelemetry.Frame> RENDER_KEY = new ContextKey<>(GasTelemetry.Frame.TYPE.id());
    private static boolean enabled;
    private static ClientLevel level;
    private static long expiry;
    private static GasTelemetry.Frame frame;

    private GasOverlay() {}

    @SubscribeEvent
    public static void commands(RegisterClientCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("aerolith").then(Commands.literal("gas")
                .then(Commands.literal("on").executes(context -> toggle(true)))
                .then(Commands.literal("off").executes(context -> toggle(false)))));
    }

    private static int toggle(boolean show) {
        enabled = show;
        if (!show) frame = null;
        if (Minecraft.getInstance().getConnection() != null && Minecraft.getInstance().getConnection().hasChannel(GasTelemetry.Request.TYPE)) {
            ClientPacketDistributor.sendToServer(new GasTelemetry.Request(show));
        }
        var player = Minecraft.getInstance().player;
        if (player != null) player.sendSystemMessage(Component.translatable(show ? "message.aerolith.gas_on" : "message.aerolith.gas_off"));
        return 1;
    }

    static void receive(GasTelemetry.Frame sample) {
        level = Minecraft.getInstance().level;
        if (level == null || !enabled) return;
        expiry = level.getGameTime() + 24;
        frame = sample;
    }

    private static boolean fresh(ClientLevel current) {
        return enabled && current != null && current == level && frame != null && current.getGameTime() < expiry;
    }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        if (level != null && (Minecraft.getInstance().level != level || level.getGameTime() >= expiry)) {
            level = null;
            frame = null;
        }
    }

    @SubscribeEvent
    public static void loggedOut(ClientPlayerNetworkEvent.LoggingOut event) {
        enabled = false;
        frame = null;
        level = null;
    }

    @SubscribeEvent
    public static void extract(ExtractLevelRenderStateEvent event) {
        if (fresh(event.getLevel())) event.getRenderState().setRenderData(RENDER_KEY, frame);
    }

    private static int argb(int alpha, int r, int g, int b) {
        return (alpha & 255) << 24 | (r & 255) << 16 | (g & 255) << 8 | (b & 255);
    }

    @SubscribeEvent
    public static void submit(SubmitCustomGeometryEvent event) {
        var sample = event.getLevelRenderState().getRenderData(RENDER_KEY);
        if (sample == null || sample.views().isEmpty()) return;
        Vec3 camera = event.getLevelRenderState().cameraRenderState.pos;
        event.getSubmitNodeCollector().submitCustomGeometry(event.getPoseStack(), RenderTypes.linesTranslucentNoDepthWrite(), (pose, out) -> {
            var position = new Vector3f();
            var normal = new Vector3f();
            for (var view : sample.views()) {
                int[] boxes = view.boxes();
                if (boxes.length >= 6) {
                    for (int b = 0; b + 5 < boxes.length; b += 6) {
                        box(out, pose, position, normal, camera,
                                view.ox() + boxes[b], view.oy() + boxes[b + 1], view.oz() + boxes[b + 2],
                                boxes[b + 3] - boxes[b], boxes[b + 4] - boxes[b + 1], boxes[b + 5] - boxes[b + 2],
                                argb(70, 200, 200, 210), 1f);
                    }
                } else {
                    box(out, pose, position, normal, camera, view.ox(), view.oy(), view.oz(), view.nx(), view.ny(), view.nz(), argb(70, 200, 200, 210), 1f);
                }
                for (int k = 0; k < view.covered().length; k++) {
                    double ox = view.outlets()[k * 3] - camera.x, oy = view.outlets()[k * 3 + 1] - camera.y, oz = view.outlets()[k * 3 + 2] - camera.z;
                    int mark = view.covered()[k] ? argb(255, 255, 40, 40) : argb(230, 60, 255, 90);
                    float r = 0.35f;
                    AirflowStreamlines.line(out, pose, position, normal, new Vec3(ox - r, oy, oz), new Vec3(ox + r, oy, oz), mark, mark, 3);
                    AirflowStreamlines.line(out, pose, position, normal, new Vec3(ox, oy - r, oz), new Vec3(ox, oy + r, oz), mark, mark, 3);
                    AirflowStreamlines.line(out, pose, position, normal, new Vec3(ox, oy, oz - r), new Vec3(ox, oy, oz + r), mark, mark, 3);
                }
                for (int i = 0; i < view.cells().length; i++) {
                    int packed = view.cells()[i];
                    double cx = view.ox() + (packed & 255) + 0.5 - camera.x, cy = view.oy() + (packed >> 8 & 255) + 0.5 - camera.y,
                            cz = view.oz() + (packed >> 16 & 255) + 0.5 - camera.z;
                    float g = view.gauge()[i], h = view.heat()[i];
                    float strength = Math.clamp(Math.abs(g) / 100_000f, 0, 1);
                    float warm = Math.clamp(h / 1500f, 0, 1);
                    float size = 0.12f + 0.38f * Math.max(strength, warm);
                    int alpha = 70 + (int) (150 * Math.max(strength, warm));
                    int color = g >= 0
                            ? argb(alpha, 255, (int) (60 + 180 * warm), (int) (30 + 40 * (1 - strength) * warm))
                            : argb(alpha, 60, 130, 255);
                    AirflowStreamlines.line(out, pose, position, normal, new Vec3(cx - size, cy, cz), new Vec3(cx + size, cy, cz), color, color, 2);
                    AirflowStreamlines.line(out, pose, position, normal, new Vec3(cx, cy - size, cz), new Vec3(cx, cy + size, cz), color, color, 2);
                    AirflowStreamlines.line(out, pose, position, normal, new Vec3(cx, cy, cz - size), new Vec3(cx, cy, cz + size), color, color, 2);
                }
            }
        });
    }

    private static void box(com.mojang.blaze3d.vertex.VertexConsumer out, com.mojang.blaze3d.vertex.PoseStack.Pose pose,
            Vector3f position, Vector3f normal, Vec3 camera, int x, int y, int z, int sx, int sy, int sz, int color, float width) {
        double x0 = x - camera.x, y0 = y - camera.y, z0 = z - camera.z, x1 = x0 + sx, y1 = y0 + sy, z1 = z0 + sz;
        Vec3[] c = {new Vec3(x0, y0, z0), new Vec3(x1, y0, z0), new Vec3(x1, y0, z1), new Vec3(x0, y0, z1),
                new Vec3(x0, y1, z0), new Vec3(x1, y1, z0), new Vec3(x1, y1, z1), new Vec3(x0, y1, z1)};
        int[][] edges = {{0, 1}, {1, 2}, {2, 3}, {3, 0}, {4, 5}, {5, 6}, {6, 7}, {7, 4}, {0, 4}, {1, 5}, {2, 6}, {3, 7}};
        for (int[] e : edges) AirflowStreamlines.line(out, pose, position, normal, c[e[0]], c[e[1]], color, color, width);
    }

    private static String kpa(float pascals) {
        return String.format(Locale.ROOT, "%+.1f", pascals / 1000f);
    }

    @SubscribeEvent
    public static void hud(RenderGuiEvent.Post event) {
        var client = Minecraft.getInstance();
        if (!fresh(client.level) || client.gui.hud.isHidden()) return;
        var gui = event.getGuiGraphics();
        var lines = new java.util.ArrayList<Component>();
        lines.add(Component.translatable("message.aerolith.gas_hud", frame.nozzles(), frame.groups(),
                String.format(Locale.ROOT, "%.2f", frame.workerMillis()), String.format(Locale.ROOT, "%.2f", frame.mainMillis()),
                String.format(Locale.ROOT, "%.1f", frame.budgetMillis()), frame.skipped()));
        if (frame.waterKgPerSecond() > 0) {
            lines.add(Component.translatable("message.aerolith.gas_water", String.format(Locale.ROOT, "%.0f", frame.waterKgPerSecond()),
                    String.format(Locale.ROOT, "%.1f", frame.steamKgPerSecond()), String.format(Locale.ROOT, "%.1f", frame.latentWatts() / 1e6)));
        }
        if (frame.views().isEmpty()) lines.add(Component.translatable("message.aerolith.gas_none"));
        int number = 0;
        for (var v : frame.views()) {
            number++;
            lines.add(Component.translatable("message.aerolith.gas_nozzle", number, v.nozzles(),
                    Component.translatable("message.aerolith.gas_status_" + Math.min(v.status(), 2)),
                    kpa(v.outletGauge()), kpa(v.peakGauge()), v.activeCells(), String.format(Locale.ROOT, "%.2f", v.millis()),
                    v.nx(), v.ny(), v.nz()));
            boolean anyCovered = false;
            for (boolean c : v.covered()) anyCovered |= c;
            if (anyCovered) {
                lines.add(Component.translatable("message.aerolith.gas_covered", kpa(v.trappedGauge())));
            }
            lines.add(Component.translatable("message.aerolith.gas_walls", v.wallCount(),
                    String.format(Locale.ROOT, "%.1f", v.wallForceNewtons() / 1000f),
                    String.format(Locale.ROOT, "%.0f", v.wallHeatWatts() / 1000f), v.iterations(),
                    String.format(Locale.ROOT, "%.0e", v.residual())));
        }
        lines.add(Component.translatable("message.aerolith.gas_legend"));
        int width = 0;
        for (var l : lines) width = Math.max(width, client.font.width(l));
        int top = 66;
        gui.fill(8, top - 6, 22 + width, top + 12 * lines.size() - 2, 0xD0111C27);
        int y = top;
        for (var l : lines) {
            gui.text(client.font, l, 15, y, 0xFFB8E6C8, false);
            y += 12;
        }
    }
}
