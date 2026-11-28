package dev.aerolith;

import java.util.ArrayList;
import java.util.List;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.util.ARGB;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;

/** A visual approximation: potential-flow streamlines around an ellipsoid enclosing the craft. */
final class AirflowStreamlines {
    private static final int POINTS = 37;
    private static final int INNER_CURVES = 12;
    private static final int OUTER_CURVES = 8;
    private static final int COOL = 0x198FC4;
    private static final int BRIGHT = 0xAFF9FF;

    private final List<Vec3[]> curves;

    private AirflowStreamlines(List<Vec3[]> curves) {
        this.curves = curves;
    }

    static AirflowStreamlines around(AABB bounds, Vec3 localFlow) {
        Vec3 half = new Vec3(shellRadius(bounds.getXsize()), shellRadius(bounds.getYsize()), shellRadius(bounds.getZsize()));
        // Work in the ellipsoid's normalized space, where the obstacle is a unit sphere.
        Vec3 axis = localFlow.multiply(1 / half.x, 1 / half.y, 1 / half.z).normalize();
        Vec3 side = axis.cross(Math.abs(axis.y) < 0.85 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0)).normalize();
        Vec3 up = axis.cross(side);
        double axialScale = axis.multiply(half).length();
        double incoming = 1.25 + Math.min(1.55, 12 / axialScale);
        double outgoing = 1.25 + Math.min(2.20, 20 / axialScale);
        Vec3 center = bounds.getCenter();
        List<Vec3[]> lines = new ArrayList<>(INNER_CURVES + OUTER_CURVES);
        ring(lines, INNER_CURVES, 0, 0.38, -incoming, outgoing, axis, side, up, half, center);
        ring(lines, OUTER_CURVES, 0.5, 0.88, -incoming, outgoing, axis, side, up, half, center);
        return new AirflowStreamlines(lines);
    }

    private static double shellRadius(double width) {
        return width * (Math.sqrt(3) / 2) + 0.14;
    }

    private static void ring(List<Vec3[]> lines, int count, double stagger, double impact,
            double from, double to, Vec3 axis, Vec3 side, Vec3 up, Vec3 half, Vec3 center) {
        for (int i = 0; i < count; i++) {
            double angle = (i + stagger) * Math.TAU / count;
            Vec3 radial = side.scale(Math.cos(angle)).add(up.scale(Math.sin(angle)));
            Vec3[] points = new Vec3[POINTS];
            for (int j = 0; j < POINTS; j++) {
                double distance = Mth.lerp(j / (double) (POINTS - 1), from, to);
                double radius = radiusAt(distance, impact);
                points[j] = center.add(axis.scale(distance).add(radial.scale(radius)).multiply(half));
            }
            lines.add(points);
        }
    }

    private static double radiusAt(double along, double impact) {
        // Solve r² (1 - 1/(along² + r²)^(3/2)) = impact² outside the sphere.
        double low = Math.max(impact, Math.sqrt(Math.max(0, 1 - along * along)));
        double high = impact + 1.25;
        for (int i = 0; i < 12; i++) {
            double radius = (low + high) * 0.5;
            double distanceSquared = along * along + radius * radius;
            double flux = radius * radius * (1 - 1 / (distanceSquared * Math.sqrt(distanceSquared)));
            if (flux < impact * impact) low = radius;
            else high = radius;
        }
        return high;
    }

    static void submitLoads(PoseStack stack, SubmitNodeCollector collector, List<AirflowTelemetry.Load> loads) {
        collector.submitCustomGeometry(stack, RenderTypes.linesTranslucentNoDepthWrite(), (pose, out) -> {
            double peak = AirflowOverlay.peakForce(loads);
            var normal = new Vector3f();
            var position = new Vector3f();
            for (var load : loads) {
                double magnitude = load.force().length();
                float intensity = (float) Math.sqrt(magnitude / peak);
                int color = ARGB.srgbLerp(intensity, 0xFF4CBDE0, 0xFFFF7B3B);
                Vec3 direction = load.force().scale(1 / magnitude);
                // A force into the hull can be read from outside as an arrow pointing to its application point.
                Vec3 tip = load.point().subtract(direction.scale(0.08));
                Vec3 tail = tip.subtract(direction.scale(0.3 + 1.9 * intensity));
                Vec3 base = tip.subtract(direction.scale(0.26));
                Vec3 spread = direction.cross(Math.abs(direction.y) < 0.85 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0))
                        .normalize().scale(0.15);
                line(out, pose, position, normal, tail, tip, color, color, 2.4f);
                line(out, pose, position, normal, base.add(spread), tip, color, color, 2.4f);
                line(out, pose, position, normal, base.subtract(spread), tip, color, color, 2.4f);
            }
        });
    }

    private static void line(VertexConsumer out, PoseStack.Pose pose, Vector3f position, Vector3f normal,
            Vec3 from, Vec3 to, int before, int after, float width) {
        pose.transformNormal((float) (to.x - from.x), (float) (to.y - from.y), (float) (to.z - from.z), normal).normalize();
        vertex(out, pose, position, normal, from, before, width);
        vertex(out, pose, position, normal, to, after, width);
    }

    private static void vertex(VertexConsumer out, PoseStack.Pose pose, Vector3f position, Vector3f normal,
            Vec3 point, int color, float width) {
        pose.pose().transformPosition((float) point.x, (float) point.y, (float) point.z, position);
        out.addVertex(position).setColor(color).setNormal(normal.x, normal.y, normal.z).setLineWidth(width);
    }

    record Frame(AirflowStreamlines streamlines, double phase, float visibility) {
        void submit(PoseStack stack, SubmitNodeCollector collector) {
            collector.submitCustomGeometry(stack, RenderTypes.linesTranslucentNoDepthWrite(), this::draw);
        }

        private void draw(PoseStack.Pose pose, VertexConsumer out) {
            Vector3f normal = new Vector3f();
            Vector3f position = new Vector3f();
            for (int i = 0; i < streamlines.curves.size(); i++) {
                Vec3[] line = streamlines.curves.get(i);
                float width = i < INNER_CURVES ? 2.2f : 1.45f;
                float strength = i < INNER_CURVES ? visibility : visibility * 0.65f;
                int before = color(0, i, strength);
                for (int j = 1; j < line.length; j++) {
                    Vec3 from = line[j - 1];
                    Vec3 to = line[j];
                    int after = color(j / (double) (line.length - 1), i, strength);
                    line(out, pose, position, normal, from, to, before, after, width);
                    before = after;
                }
            }
        }

        private int color(double along, int line, float strength) {
            double pulse = along * 2.8 - phase + (line % 4) * 0.12;
            pulse -= Math.floor(pulse);
            // A long tail and a short, brighter head make it clear which way the air is moving.
            float head = (float) Math.max(0, 1 - Math.abs(pulse - 0.63) / (pulse < 0.63 ? 0.33 : 0.10));
            float taper = (float) Math.min(1, Math.min(along * 7, (1 - along) * 5));
            int rgb = ARGB.srgbLerp(head, COOL, BRIGHT);
            return ARGB.color(Math.round((68 + 175 * head) * strength * taper), rgb);
        }

    }
}
