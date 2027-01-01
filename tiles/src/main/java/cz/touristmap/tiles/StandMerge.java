package cz.touristmap.tiles;

import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.geo.GeometryException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.locationtech.jts.geom.Geometry;

/**
 * Removes stand numbers that are in OSM twice: where the passengers wait (platform) and where the bus stops
 * (stop position on the road). The number at the platform stays. Some bus stations have only the stop positions;
 * their numbers stay too.
 */
final class StandMerge {

    /** Attribute of stop positions, set by the profile and removed by {@link #merge}. */
    static final String ON_ROAD = "_on_road";

    /** Distance in metres up to which the same number on the road and at a platform is one stand. */
    private static final double DISTANCE = 50;

    /** Tile buffer in pixels (about 50 m at zoom 14), so a platform behind the tile edge is found too. */
    static final double BUFFER = 8;

    private StandMerge() {}

    static List<VectorTile.Feature> merge(List<VectorTile.Feature> items, int zoom) throws GeometryException {
        double metresPerPixel = 40_075_016.686 * Math.cos(Math.toRadians(49.8)) / (256.0 * (1 << zoom));
        double distance = DISTANCE / metresPerPixel;
        List<VectorTile.Feature> result = new ArrayList<>();
        Map<Object, List<Geometry>> platforms = new HashMap<>();
        for (VectorTile.Feature item : items) {
            if (!item.tags().containsKey(ON_ROAD)) {
                result.add(item);
                platforms.computeIfAbsent(item.tags().get("ref"), k -> new ArrayList<>()).add(item.geometry().decode());
            }
        }
        for (VectorTile.Feature item : items) {
            if (item.tags().containsKey(ON_ROAD)) {
                Geometry point = item.geometry().decode();
                if (platforms.getOrDefault(item.tags().get("ref"), List.of()).stream()
                    .noneMatch(p -> p.isWithinDistance(point, distance))) {
                    Map<String, Object> attrs = new HashMap<>(item.tags());
                    attrs.remove(ON_ROAD);
                    result.add(new VectorTile.Feature(item.layer(), item.id(), item.geometry(), attrs, item.group()));
                }
            }
        }
        return result;
    }
}
