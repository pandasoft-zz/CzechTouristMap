package cz.touristmap.tiles;

import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.geo.GeometryException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.linearref.LengthIndexedLine;
import org.locationtech.jts.operation.distance.DistanceOp;

/**
 * Replaces marked pedestrian crossings with a short line straight across the road. In OSM a crossing goes from
 * sidewalk to sidewalk, often at a slant, so its stripes would lie also beside the road and the last one would be
 * cut. The new line is centred on the road, perpendicular to it, and as long as a whole number of stripes.
 *
 * <p>A crossing without a road in the map (parking aisles, closed yards) becomes a paved path, so the paths stay
 * connected.
 *
 * <p>Runs after the roads are merged and simplified, so a crossing is centred on the road as it is drawn.
 * Geometries are in tile pixels (256 per tile).
 */
final class CrossingClip {

    /**
     * Half of the road width in metres from zoom 17: ROAD_WIDTH and widthFactor of the style, where one pixel at
     * zoom 17 is 0.385 m. Keep in sync with style/layers/base.mjs.
     */
    private static final Map<String, Double> HALF_WIDTH = Map.of(
        "motorway", 2.6,
        "trunk", 2.5,
        "primary", 2.7,
        "secondary", 2.5,
        "tertiary", 2.3,
        "minor", 2.3,
        "service", 1.2
    );

    private static final double MAX_HALF_WIDTH = HALF_WIDTH.values().stream().max(Double::compare).orElseThrow();

    /**
     * Length in metres of a crossing by road kind: 5 stripes, 2 on service roads.
     * Equal to the dash pattern of the style (CROSSING and CROSSING_SCALE in style/layers/base.mjs).
     */
    private static final Map<String, Double> LENGTH = Map.of(
        "motorway", 4.98,
        "trunk", 4.75,
        "primary", 5.20,
        "secondary", 4.86,
        "tertiary", 4.52,
        "minor", 4.52,
        "service", 2.02
    );

    /** A line longer by up to this only adds a part of the next gap, which is not visible. */
    private static final double SPARE_LENGTH = 0.3;

    /** Search for the best grid points: steps to each side, and weights of the errors (the angle has 1). */
    private static final int SEARCH = 3;
    private static final double SHIFT_WEIGHT = 4;
    private static final double SLIDE_WEIGHT = 0.01;

    /**
     * A crossing belongs to a road when it comes this close to the centre line, as a share of the half width.
     * Not zero: a crossing is often split at a traffic island, and the parts end beside the centre line.
     */
    private static final double TOUCH = 0.6;

    /** Crossings of one road closer than this, in metres, are one crossing: two halves, or a road split there. */
    private static final double SAME = 3;

    /** Distance in metres to both sides over which the direction of a road or a crossing is measured. */
    private static final double DIRECTION = 3;

    /**
     * Smallest sine of the angle between a crossing and a road. Near a junction a crossing also comes close to the
     * end of the other road, but runs along it.
     */
    private static final double MIN_SINE = 0.5;

    /** Vector tile coordinates per pixel (extent 4096). */
    private static final double GRID = 16;

    private static final GeometryFactory FACTORY = new GeometryFactory();

    private record Road(String kind, Geometry line) {}

    /** Place where a crossing meets a road: point on the centre line and unit vector of the road. */
    private record Place(VectorTile.Feature item, String kind, Coordinate point, Coordinate along, double sine) {

        boolean isSame(Place other, double distance) {
            double cos = Math.abs(along.x * other.along.x + along.y * other.along.y);
            return cos > 0.7 && point.distance(other.point) < distance;
        }
    }

    private CrossingClip() {}

    static List<VectorTile.Feature> clip(List<VectorTile.Feature> items, int zoom) throws GeometryException {
        if (items.stream().noneMatch(CrossingClip::isCrossing)) {
            return items;
        }
        double metresPerPixel = 40_075_016.686 * Math.cos(Math.toRadians(49.8)) / (256.0 * (1 << zoom));
        STRtree roads = new STRtree();
        for (VectorTile.Feature item : items) {
            if (HALF_WIDTH.containsKey(kind(item)) && !item.tags().containsKey("tunnel")) {
                for (Geometry line : lines(item)) {
                    roads.insert(line.getEnvelopeInternal(), new Road(kind(item), line));
                }
            }
        }
        List<VectorTile.Feature> result = new ArrayList<>();
        List<Place> places = new ArrayList<>();
        for (VectorTile.Feature item : items) {
            if (!isCrossing(item)) {
                result.add(item);
                continue;
            }
            for (Geometry line : lines(item)) {
                List<Place> found = places(item, line, roads, metresPerPixel);
                if (found.isEmpty()) {
                    Map<String, Object> attrs = new HashMap<>(item.tags());
                    attrs.put("kind", "path");
                    attrs.put("paved", 1);
                    result.add(copy(item, line, attrs));
                }
                places.addAll(found);
            }
        }
        // Wider roads first, so the same place always keeps the longer line.
        places.sort(Comparator.comparingDouble((Place p) -> -HALF_WIDTH.get(p.kind))
            .thenComparing(Place::point));
        List<Place> kept = new ArrayList<>();
        for (Place place : places) {
            if (kept.stream().noneMatch(k -> k.isSame(place, SAME / metresPerPixel))) {
                kept.add(place);
                Map<String, Object> attrs = new HashMap<>(place.item.tags());
                attrs.put("over", place.kind);
                result.add(copy(place.item, across(place, LENGTH.get(place.kind) / metresPerPixel,
                    SPARE_LENGTH / metresPerPixel), attrs));
            }
        }
        return result;
    }

    private static List<Place> places(VectorTile.Feature item, Geometry crossing, STRtree roads,
        double metresPerPixel) {
        List<Place> all = new ArrayList<>();
        var box = crossing.getEnvelopeInternal();
        box.expandBy(MAX_HALF_WIDTH / metresPerPixel);
        for (Object found : roads.query(box)) {
            Road road = (Road) found;
            DistanceOp nearest = new DistanceOp(road.line, crossing);
            if (nearest.distance() > TOUCH * HALF_WIDTH.get(road.kind) / metresPerPixel) {
                continue;
            }
            // One crossing can cross both carriageways, and after the merge they can be one line.
            Coordinate[] points = nearest.distance() > 0
                ? new Coordinate[] {nearest.nearestPoints()[0]}
                : road.line.intersection(crossing).getCoordinates();
            for (Coordinate point : points) {
                Coordinate along = direction(road.line, point, DIRECTION / metresPerPixel);
                Coordinate walk = direction(crossing, point, DIRECTION / metresPerPixel);
                double sine = Math.abs(along.x * walk.y - along.y * walk.x);
                all.add(new Place(item, road.kind, point, along, sine));
            }
        }
        List<Place> crossed = all.stream().filter(p -> p.sine >= MIN_SINE).toList();
        // A very slanted crossing still gets one place: the road that it crosses at the largest angle.
        return crossed.isEmpty()
            ? all.stream().max(Comparator.comparingDouble(Place::sine)).map(List::of).orElse(List.of())
            : crossed;
    }

    /** Unit vector of the line around the point. */
    private static Coordinate direction(Geometry line, Coordinate point, double distance) {
        LengthIndexedLine indexed = new LengthIndexedLine(line);
        double at = indexed.project(point);
        Coordinate a = indexed.extractPoint(Math.max(at - distance, indexed.getStartIndex()));
        Coordinate b = indexed.extractPoint(Math.min(at + distance, indexed.getEndIndex()));
        double length = a.distance(b);
        return length == 0 ? new Coordinate(1, 0) : new Coordinate((b.x - a.x) / length, (b.y - a.y) / length);
    }

    /**
     * Line across the road with both ends on the grid of the tile. The grid step is 0.4 m, so plain rounding turns
     * such a short line by several degrees and moves it off the centre. This takes the pair of grid points with the
     * best angle and centre. The line may start on either side and move a little along the road.
     */
    private static LineString across(Place place, double length, double spare) {
        Coordinate along = place.along;
        Coordinate best = null;
        Coordinate bestEnd = null;
        double bestCost = Double.MAX_VALUE;
        for (int side = -1; side <= 1; side += 2) {
            double acrossX = -along.y * side;
            double acrossY = along.x * side;
            double reach = length + spare / 2;
            for (Coordinate a : gridAround(place.point.x - acrossX * length / 2,
                place.point.y - acrossY * length / 2, SEARCH)) {
                for (Coordinate b : gridAround(a.x + acrossX * reach, a.y + acrossY * reach, 1)) {
                    double actual = a.distance(b);
                    double skew = ((b.x - a.x) * along.x + (b.y - a.y) * along.y) / actual * length;
                    double lengthError = Math.max(0, Math.max(length - actual, actual - length - spare));
                    // The stripes start at the first point, so their middle is not the middle of the line.
                    double middleX = a.x + (b.x - a.x) / actual * length / 2 - place.point.x;
                    double middleY = a.y + (b.y - a.y) / actual * length / 2 - place.point.y;
                    double shift = middleX * acrossX + middleY * acrossY;
                    double slide = middleX * along.x + middleY * along.y;
                    double cost = skew * skew + SHIFT_WEIGHT * (shift * shift + lengthError * lengthError)
                        + SLIDE_WEIGHT * slide * slide;
                    if (cost < bestCost) {
                        bestCost = cost;
                        best = a;
                        bestEnd = b;
                    }
                }
            }
        }
        return FACTORY.createLineString(new Coordinate[] {best, bestEnd});
    }

    private static List<Coordinate> gridAround(double x, double y, int steps) {
        List<Coordinate> points = new ArrayList<>();
        for (int dx = -steps; dx <= steps; dx++) {
            for (int dy = -steps; dy <= steps; dy++) {
                points.add(new Coordinate((Math.round(x * GRID) + dx) / GRID, (Math.round(y * GRID) + dy) / GRID));
            }
        }
        return points;
    }

    /** Merged features have many lines in one geometry. */
    private static List<Geometry> lines(VectorTile.Feature item) throws GeometryException {
        Geometry geometry = item.geometry().decode();
        List<Geometry> lines = new ArrayList<>();
        for (int i = 0; i < geometry.getNumGeometries(); i++) {
            if (geometry.getGeometryN(i).getLength() > 0) {
                lines.add(geometry.getGeometryN(i));
            }
        }
        return lines;
    }

    private static VectorTile.Feature copy(VectorTile.Feature item, Geometry geometry, Map<String, Object> attrs) {
        return new VectorTile.Feature(item.layer(), item.id(), VectorTile.encodeGeometry(geometry), attrs,
            item.group());
    }

    private static String kind(VectorTile.Feature item) {
        return String.valueOf(item.tags().get("kind"));
    }

    private static boolean isCrossing(VectorTile.Feature item) {
        return "crossing".equals(kind(item));
    }
}
