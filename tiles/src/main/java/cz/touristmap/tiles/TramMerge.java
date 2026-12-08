package cz.touristmap.tiles;

import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.geo.GeometryException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.locationtech.jts.densify.Densifier;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineSegment;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.index.quadtree.Quadtree;
import org.locationtech.jts.operation.linemerge.LineMerger;
import org.locationtech.jts.simplify.DouglasPeuckerSimplifier;

/**
 * Draws double tram tracks as one line in the middle between the tracks, as on mapy.cz.
 *
 * <p>Ways with the same attributes are joined end to end first. Then, from the line with the longest way down,
 * each line is snapped onto the lines already kept wherever it runs parallel to them within {@link #DISTANCE};
 * the snapped parts are dropped. The remaining parts start and end on the kept lines with a slanted joint, so
 * switches and junction curves stay connected. Crossing tracks and curves are not parallel, so they stay.
 * At the end each kept line moves to the middle of the tracks snapped onto it, and the joints move with it.
 *
 * <p>Geometries are in tile pixels (256 per tile).
 */
final class TramMerge {

    /**
     * Attribute with the length of the whole OSM way, set by the profile and removed by {@link #merge}. The order
     * of the lines must not depend on the tile: with lengths clipped to the tile, neighbouring tiles keep
     * different tracks and the line jumps at the tile edge.
     */
    static final String LENGTH = "_length";

    /**
     * Distance in metres up to which two parallel tram tracks count as one line. Double tracks are 3–3.5 m
     * apart. Separate lines, such as the two double tracks at Brno main station (7.7 m), must stay apart:
     * with a larger distance a track can snap onto the neighbouring line, and the middle is wrong.
     */
    private static final double DISTANCE = 5;

    /** Largest angle between two tram tracks that still count as parallel. */
    private static final double PARALLEL_COS = Math.cos(Math.toRadians(25));

    /** Smoothing passes over the shift to the middle, so the line bends softly where a track leaves. */
    private static final int SMOOTHING_PASSES = 4;

    private static final GeometryFactory FACTORY = new GeometryFactory();

    /** Longer ways first; ways of the same length by id, so the order is the same in all tiles. */
    private static final Comparator<VectorTile.Feature> LONGEST_WAY_FIRST =
        Comparator.comparingDouble((VectorTile.Feature f) -> -wayLength(f)).thenComparingLong(VectorTile.Feature::id);

    /** Ways with the same attributes joined end to end; {@code longest} is the longest of the ways. */
    private record TramLine(Map<String, Object> attrs, LineString line, VectorTile.Feature longest) {}

    /** A vertex snapped onto a kept segment at {@code fraction}; it moves with the segment. */
    private record Anchor(Coordinate point, LineSegment on, double fraction) {}

    private final double distance;
    /** Segments of the kept lines. A quadtree, because segments are added after queries. */
    private final Quadtree kept = new Quadtree();
    /** Snapped position of each snapped vertex, to connect loose ends of other lines. */
    private final Map<Coordinate, Coordinate> snappedAt = new HashMap<>();
    private final List<Anchor> anchors = new ArrayList<>();
    /** Offsets of the snapped tracks at each kept vertex, per line: sum of x, sum of y, weight. */
    private final Map<Coordinate, Map<Integer, double[]>> offsets = new IdentityHashMap<>();

    private TramMerge(int zoom) {
        double metresPerPixel = 40_075_016.686 * Math.cos(Math.toRadians(49.8)) / (256.0 * (1 << zoom));
        distance = DISTANCE / metresPerPixel;
    }

    /** Replace the tram features of a rail layer tile by the merged lines; other features stay. */
    static List<VectorTile.Feature> merge(List<VectorTile.Feature> items, int zoom) throws GeometryException {
        List<VectorTile.Feature> result = new ArrayList<>();
        Map<Map<String, Object>, List<VectorTile.Feature>> groups = new LinkedHashMap<>();
        for (VectorTile.Feature item : items) {
            if ("tram".equals(item.tags().get("kind"))) {
                Map<String, Object> attrs = new HashMap<>(item.tags());
                attrs.remove(LENGTH);
                groups.computeIfAbsent(attrs, k -> new ArrayList<>()).add(item);
            } else {
                result.add(item);
            }
        }
        List<TramLine> lines = new ArrayList<>();
        for (var group : groups.entrySet()) {
            lines.addAll(joinWays(group.getKey(), group.getValue()));
        }
        lines.sort(Comparator.comparing(TramLine::longest, LONGEST_WAY_FIRST));
        TramMerge merge = new TramMerge(zoom);
        List<List<Coordinate[]>> partsOfLines = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            partsOfLines.add(merge.snap(lines.get(i).line(), i));
        }
        for (List<Coordinate[]> parts : partsOfLines) {
            parts.replaceAll(merge::connectLooseEnds);
        }
        merge.moveToMiddle(partsOfLines);
        for (int i = 0; i < lines.size(); i++) {
            List<Coordinate[]> parts = partsOfLines.get(i);
            if (parts.isEmpty()) {
                continue;
            }
            LineString[] geometries = parts.stream().map(FACTORY::createLineString).toArray(LineString[]::new);
            // Remove the dense vertices again: 1/16 px is the tile precision.
            Geometry merged = DouglasPeuckerSimplifier.simplify(FACTORY.createMultiLineString(geometries), 1.0 / 16);
            if (!merged.isEmpty()) {
                VectorTile.Feature longest = lines.get(i).longest();
                result.add(new VectorTile.Feature(longest.layer(), longest.id(), VectorTile.encodeGeometry(merged),
                    lines.get(i).attrs(), longest.group()));
            }
        }
        return result;
    }

    /** Join ways with the same attributes end to end, so a track split into several ways is one line. */
    private static List<TramLine> joinWays(Map<String, Object> attrs, List<VectorTile.Feature> ways)
        throws GeometryException {
        LineMerger merger = new LineMerger();
        // Way of each segment, to find the longest way of a joined line.
        Map<LineSegment, VectorTile.Feature> wayOf = new HashMap<>();
        for (VectorTile.Feature way : ways) {
            Geometry geometry = way.geometry().decode();
            merger.add(geometry);
            for (int g = 0; g < geometry.getNumGeometries(); g++) {
                Coordinate[] cs = geometry.getGeometryN(g).getCoordinates();
                for (int i = 1; i < cs.length; i++) {
                    LineSegment segment = new LineSegment(cs[i - 1], cs[i]);
                    segment.normalize();
                    wayOf.put(segment, way);
                }
            }
        }
        List<TramLine> lines = new ArrayList<>();
        for (Object merged : merger.getMergedLineStrings()) {
            LineString line = (LineString) merged;
            Coordinate[] cs = line.getCoordinates();
            VectorTile.Feature longest = ways.get(0);
            for (int i = 1; i < cs.length; i++) {
                LineSegment segment = new LineSegment(cs[i - 1], cs[i]);
                segment.normalize();
                VectorTile.Feature way = wayOf.get(segment);
                if (way != null && LONGEST_WAY_FIRST.compare(way, longest) < 0) {
                    longest = way;
                }
            }
            lines.add(new TramLine(attrs, line, longest));
        }
        return lines;
    }

    private static double wayLength(VectorTile.Feature feature) {
        return feature.tags().get(LENGTH) instanceof Number length ? length.doubleValue() : 0;
    }

    /**
     * Snap a line onto the kept lines and return the parts that are not snapped. A part that starts or ends on
     * a kept line joins it at a slant: the joint is moved along the kept line by up to twice the gap, so there
     * is no sharp step. The parts become kept lines.
     */
    private List<Coordinate[]> snap(LineString line, int id) {
        // Dense vertices, so the snapping follows the kept line. Copies, because the vertices move later.
        Coordinate[] dense = Densifier.densify(line, distance / 2).getCoordinates();
        int n = dense.length;
        Coordinate[] cs = new Coordinate[n];
        Coordinate[] moved = new Coordinate[n];
        boolean[] snapped = new boolean[n];
        for (int i = 0; i < n; i++) {
            cs[i] = dense[i].copy();
        }
        for (int i = 0; i < n; i++) {
            Anchor anchor = nearestParallel(cs[i], cs[Math.max(0, i - 1)], cs[Math.min(n - 1, i + 1)]);
            snapped[i] = anchor != null;
            moved[i] = snapped[i] ? anchor.point() : cs[i];
            if (snapped[i]) {
                anchors.add(anchor);
                snappedAt.putIfAbsent(cs[i], anchor.point());
                addOffset(anchor.on().p0, id, cs[i], anchor.point(), 1 - anchor.fraction());
                addOffset(anchor.on().p1, id, cs[i], anchor.point(), anchor.fraction());
            }
        }
        List<Coordinate[]> parts = new ArrayList<>();
        int a = 0;
        while (a < n - 1) {
            if (snapped[a] && snapped[a + 1]) {
                a++;
                continue;
            }
            // The part runs from vertex a to vertex b; no segment in it has both ends snapped.
            int b = a + 1;
            while (b < n - 1 && !(snapped[b] && snapped[b + 1])) {
                b++;
            }
            List<Coordinate> part = new ArrayList<>();
            part.add(snapped[a] ? moved[joint(moved, snapped, a, -1, cs[a + 1].distance(moved[a]))] : cs[a]);
            for (int k = a + 1; k < b; k++) {
                part.add(moved[k]);
            }
            part.add(snapped[b] ? moved[joint(moved, snapped, b, 1, cs[b - 1].distance(moved[b]))] : cs[b]);
            parts.add(part.toArray(Coordinate[]::new));
            a = b;
        }
        for (Coordinate[] part : parts) {
            for (int i = 1; i < part.length; i++) {
                kept.insert(new Envelope(part[i - 1], part[i]), new LineSegment(part[i - 1], part[i]));
            }
        }
        return parts;
    }

    /** Snapped vertex up to twice {@code gap} away from vertex {@code from} along the kept line. */
    private static int joint(Coordinate[] moved, boolean[] snapped, int from, int step, double gap) {
        int j = from;
        double along = 0;
        while (j + step >= 0 && j + step < moved.length && snapped[j + step]) {
            along += moved[j].distance(moved[j + step]);
            if (along > 2 * gap) {
                break;
            }
            j += step;
        }
        return j;
    }

    /**
     * Nearest point on a kept line that runs parallel to the direction {@code before} → {@code after} within
     * {@link #distance} of {@code point}, or null.
     */
    private Anchor nearestParallel(Coordinate point, Coordinate before, Coordinate after) {
        double dx = after.x - before.x;
        double dy = after.y - before.y;
        double length = Math.hypot(dx, dy);
        if (length == 0) {
            return null;
        }
        Envelope search = new Envelope(point);
        search.expandBy(distance);
        LineSegment best = null;
        double bestDistance = distance;
        for (Object item : kept.query(search)) {
            LineSegment segment = (LineSegment) item;
            double d = segment.distance(point);
            if (d > bestDistance || segment.getLength() == 0) {
                continue;
            }
            double cos = Math.abs(dx * (segment.p1.x - segment.p0.x) + dy * (segment.p1.y - segment.p0.y))
                / (length * segment.getLength());
            if (cos >= PARALLEL_COS) {
                best = segment;
                bestDistance = d;
            }
        }
        if (best == null) {
            return null;
        }
        double fraction = Math.max(0, Math.min(1, best.projectionFactor(point)));
        return new Anchor(best.pointAlong(fraction), best, fraction);
    }

    /** Note that track {@code id} runs at {@code from - to} next to a kept vertex. */
    private void addOffset(Coordinate vertex, int id, Coordinate from, Coordinate to, double weight) {
        if (weight <= 0) {
            return;
        }
        double[] sum = offsets.computeIfAbsent(vertex, k -> new HashMap<>()).computeIfAbsent(id, k -> new double[3]);
        sum[0] += (from.x - to.x) * weight;
        sum[1] += (from.y - to.y) * weight;
        sum[2] += weight;
    }

    /**
     * Connect the ends of a part to the kept line when another line snapped the same vertex away, for example
     * the rest of a track at a switch.
     */
    private Coordinate[] connectLooseEnds(Coordinate[] part) {
        Coordinate start = snappedAt.get(part[0]);
        Coordinate end = snappedAt.get(part[part.length - 1]);
        if (start == null && end == null) {
            return part;
        }
        List<Coordinate> cs = new ArrayList<>(List.of(part));
        if (start != null && start != part[0]) {
            cs.add(0, start);
        }
        if (end != null && end != part[part.length - 1]) {
            cs.add(end);
        }
        return cs.toArray(Coordinate[]::new);
    }

    /**
     * Move each kept vertex to the middle of its own track and the tracks snapped onto it, smoothed along the
     * line. Then move the snapped vertices (joints) with the segments they lie on.
     */
    private void moveToMiddle(List<List<Coordinate[]>> partsOfLines) {
        Map<Coordinate, Boolean> anchored = new IdentityHashMap<>();
        for (Anchor anchor : anchors) {
            anchored.put(anchor.point(), true);
        }
        Map<Coordinate, double[]> shifts = new IdentityHashMap<>();
        for (List<Coordinate[]> parts : partsOfLines) {
            for (Coordinate[] part : parts) {
                int n = part.length;
                double[] sx = new double[n];
                double[] sy = new double[n];
                for (int k = 0; k < n; k++) {
                    Map<Integer, double[]> byTrack = offsets.get(part[k]);
                    if (byTrack == null || anchored.containsKey(part[k])) {
                        continue;
                    }
                    for (double[] sum : byTrack.values()) {
                        sx[k] += sum[0] / sum[2];
                        sy[k] += sum[1] / sum[2];
                    }
                    // The middle of this track (offset 0) and the snapped tracks.
                    sx[k] /= byTrack.size() + 1;
                    sy[k] /= byTrack.size() + 1;
                }
                for (int pass = 0; pass < SMOOTHING_PASSES; pass++) {
                    sx = smooth(sx);
                    sy = smooth(sy);
                }
                for (int k = 0; k < n; k++) {
                    if (!anchored.containsKey(part[k])) {
                        shifts.put(part[k], new double[] {sx[k], sy[k]});
                    }
                }
            }
        }
        shifts.forEach((vertex, shift) -> {
            vertex.x += shift[0];
            vertex.y += shift[1];
        });
        // In the order of snapping: a segment's own snapped vertices are placed before the vertices on it.
        for (Anchor anchor : anchors) {
            Coordinate p = anchor.on().pointAlong(anchor.fraction());
            anchor.point().x = p.x;
            anchor.point().y = p.y;
        }
    }

    private static double[] smooth(double[] values) {
        int n = values.length;
        double[] result = new double[n];
        for (int k = 0; k < n; k++) {
            double before = values[Math.max(0, k - 1)];
            double after = values[Math.min(n - 1, k + 1)];
            result[k] = (before + 2 * values[k] + after) / 4;
        }
        return result;
    }
}
