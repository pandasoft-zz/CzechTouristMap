package cz.touristmap.tiles;

import com.onthegomap.planetiler.FeatureCollector;
import com.onthegomap.planetiler.FeatureMerge;
import com.onthegomap.planetiler.Profile;
import com.onthegomap.planetiler.VectorTile;
import com.onthegomap.planetiler.geo.GeometryException;
import com.onthegomap.planetiler.reader.SourceFeature;
import com.onthegomap.planetiler.reader.osm.OsmElement;
import com.onthegomap.planetiler.reader.osm.OsmRelationInfo;
import com.onthegomap.planetiler.util.Parse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
 * Base map without POIs: land cover, water, roads, railways, buildings, boundaries and labels.
 *
 * <p>Source layers and attributes are documented in {@code docs/tile-schema.md}.
 */
public class BaseProfile implements Profile {

    /** Land cover kind for landuse / natural / leisure tags. Farmland is the map background, so it is not stored. */
    private static final Map<String, String> LANDCOVER = Map.ofEntries(
        Map.entry("landuse=forest", "forest"),
        Map.entry("natural=wood", "forest"),
        Map.entry("landuse=meadow", "grass"),
        Map.entry("landuse=grass", "grass"),
        Map.entry("natural=grassland", "grass"),
        Map.entry("landuse=village_green", "grass"),
        Map.entry("landuse=orchard", "orchard"),
        Map.entry("landuse=vineyard", "vineyard"),
        Map.entry("landuse=plant_nursery", "orchard"),
        Map.entry("natural=scrub", "scrub"),
        Map.entry("natural=heath", "heath"),
        Map.entry("natural=wetland", "wetland"),
        Map.entry("landuse=residential", "residential"),
        Map.entry("landuse=industrial", "industrial"),
        Map.entry("landuse=commercial", "industrial"),
        Map.entry("landuse=retail", "industrial"),
        Map.entry("landuse=farmyard", "farmyard"),
        Map.entry("landuse=cemetery", "cemetery"),
        Map.entry("amenity=grave_yard", "cemetery"),
        Map.entry("leisure=park", "park"),
        Map.entry("leisure=garden", "park"),
        Map.entry("landuse=allotments", "allotments"),
        Map.entry("landuse=quarry", "quarry"),
        Map.entry("natural=bare_rock", "rock"),
        Map.entry("natural=scree", "scree"),
        Map.entry("natural=sand", "sand"),
        Map.entry("leisure=pitch", "sport"),
        Map.entry("leisure=golf_course", "sport")
    );

    private static final String[] LANDCOVER_KEYS = {"landuse", "natural", "leisure", "amenity"};

    /** Min zoom for each land cover kind. Small areas are dropped by min pixel size. */
    private static final Map<String, Integer> LANDCOVER_MINZOOM = Map.ofEntries(
        Map.entry("forest", 7),
        Map.entry("residential", 8),
        Map.entry("industrial", 10),
        Map.entry("grass", 10),
        Map.entry("orchard", 11),
        Map.entry("vineyard", 11),
        Map.entry("scrub", 11),
        Map.entry("heath", 11),
        Map.entry("wetland", 11),
        Map.entry("farmyard", 12),
        Map.entry("cemetery", 12),
        Map.entry("park", 12),
        Map.entry("allotments", 12),
        Map.entry("quarry", 11),
        Map.entry("rock", 12),
        Map.entry("scree", 12),
        Map.entry("sand", 12),
        Map.entry("sport", 13)
    );

    /** Road kind and min zoom. */
    private record RoadClass(String kind, int minZoom, int rank) {}

    /** OSM surface values of paved paths (attribute paved=1 on path, cycleway, steps). */
    private static final Set<String> PAVED_SURFACES = Set.of(
        "paved", "asphalt", "concrete", "concrete:plates", "concrete:lanes", "paving_stones",
        "paving_stones:lanes", "sett", "cobblestone", "unhewn_cobblestone", "bricks", "metal", "chipseal");

    private static final Map<String, RoadClass> ROADS = Map.ofEntries(
        Map.entry("motorway", new RoadClass("motorway", 5, 9)),
        Map.entry("motorway_link", new RoadClass("motorway", 11, 9)),
        Map.entry("trunk", new RoadClass("trunk", 6, 8)),
        Map.entry("trunk_link", new RoadClass("trunk", 11, 8)),
        Map.entry("primary", new RoadClass("primary", 7, 7)),
        Map.entry("primary_link", new RoadClass("primary", 12, 7)),
        Map.entry("secondary", new RoadClass("secondary", 9, 6)),
        Map.entry("secondary_link", new RoadClass("secondary", 12, 6)),
        Map.entry("tertiary", new RoadClass("tertiary", 10, 5)),
        Map.entry("tertiary_link", new RoadClass("tertiary", 13, 5)),
        Map.entry("unclassified", new RoadClass("minor", 11, 4)),
        Map.entry("residential", new RoadClass("minor", 12, 4)),
        Map.entry("living_street", new RoadClass("minor", 13, 4)),
        Map.entry("road", new RoadClass("minor", 13, 4)),
        Map.entry("pedestrian", new RoadClass("pedestrian", 13, 3)),
        Map.entry("service", new RoadClass("service", 13, 3)),
        Map.entry("track", new RoadClass("track", 12, 2)),
        Map.entry("path", new RoadClass("path", 13, 1)),
        Map.entry("footway", new RoadClass("path", 14, 1)),
        Map.entry("bridleway", new RoadClass("path", 13, 1)),
        Map.entry("cycleway", new RoadClass("cycleway", 13, 1)),
        Map.entry("steps", new RoadClass("steps", 14, 1))
    );

    private static final Map<String, Integer> PLACE_MINZOOM = Map.of(
        "city", 5,
        "town", 8,
        "village", 11,
        "suburb", 12,
        "hamlet", 13,
        "isolated_dwelling", 14,
        "locality", 14
    );

    /** Administrative boundary relation, stored on member ways. */
    private record AdminInfo(long id, int adminLevel) implements OsmRelationInfo {}

    @Override
    public List<OsmRelationInfo> preprocessOsmRelation(OsmElement.Relation relation) {
        if (relation.hasTag("type", "boundary") && relation.hasTag("boundary", "administrative")) {
            Integer level = Parse.parseIntOrNull(relation.getString("admin_level"));
            if (level != null && (level == 2 || level == 6)) {
                return List.of(new AdminInfo(relation.id(), level));
            }
        }
        return null;
    }

    @Override
    public void processFeature(SourceFeature sf, FeatureCollector features) {
        if (sf.canBePolygon()) {
            processArea(sf, features);
        }
        if (sf.canBeLine()) {
            processLine(sf, features);
        }
        if (sf.isPoint()) {
            processPoint(sf, features);
        }
        if (sf.canBeLine() && sf.hasRelationInfo()) {
            processBoundary(sf, features);
        }
    }

    private void processArea(SourceFeature sf, FeatureCollector features) {
        // Water areas
        if (sf.hasTag("natural", "water") || sf.hasTag("waterway", "riverbank")
            || sf.hasTag("landuse", "reservoir", "basin")) {
            if (sf.hasTag("water", "wastewater", "swimming_pool") || sf.hasTag("leisure", "swimming_pool")) {
                return;
            }
            features.polygon("water")
                .setMinZoom(6)
                .setMinPixelSize(2);
            String name = sf.getString("name");
            if (name != null) {
                features.pointOnSurface("water_labels")
                    .setAttr("name", name)
                    .setMinZoom(features.getMinZoomForPixelSize(64))
                    .setPointLabelGridSizeAndLimit(13, 64, 1);
            }
            return;
        }

        // Pedestrian areas: squares and pedestrian zones drawn as areas. They lie above other land cover.
        if (sf.hasTag("highway", "pedestrian", "footway") && sf.hasTag("area", "yes")
            || sf.hasTag("area:highway", "pedestrian", "footway") || sf.hasTag("place", "square")) {
            features.polygon("landcover")
                .setAttr("kind", "pedestrian")
                .setMinZoom(13)
                .setMinPixelSize(2)
                .setSortKey(10);
            return;
        }

        // Land cover
        String kind = landcoverKind(sf);
        if (kind != null) {
            var feature = features.polygon("landcover")
                .setAttr("kind", kind)
                .setMinZoom(LANDCOVER_MINZOOM.getOrDefault(kind, 12))
                .setMinPixelSize(2);
            if (kind.equals("forest")) {
                String leaf = sf.getString("leaf_type");
                if ("needleleaved".equals(leaf)) {
                    feature.setAttrWithMinzoom("leaf", "needle", 12);
                }
            }
        }

        // Buildings
        if (sf.hasTag("building") && !sf.hasTag("building", "no")) {
            features.polygon("buildings")
                .setMinZoom(13)
                .setMinPixelSize(1)
                .setPixelTolerance(0.4);
        }

        // Named rocks drawn as areas: one rock symbol inside.
        if (sf.hasTag("natural", "rock") && sf.hasTag("name")) {
            features.pointOnSurface("rocks")
                .setAttr("name", sf.getString("name"))
                .setMinZoom(13)
                .setPointLabelGridSizeAndLimit(13, 32, 2);
        }

        // Protected areas (national parks, CHKO, nature reserves) and military areas
        String protectedKind = protectedKind(sf);
        if (protectedKind != null) {
            features.polygon("protected")
                .setAttr("kind", protectedKind)
                .setAttr("name", sf.getString("name"))
                .setMinZoom(protectedMinZoom(sf, protectedKind))
                .setMinPixelSize(4);
            String name = sf.getString("name");
            if (name != null) {
                // One label inside the area, when the area is about 100 px wide. Small areas get it at
                // zoom 14, the last tile zoom; a later min zoom would drop the label.
                int labelZoom = Math.min(14, features.getMinZoomForPixelSize(100));
                features.pointOnSurface("protected_labels")
                    .setAttr("kind", protectedKind)
                    .setAttr("name", sf.hasTag("short_name") ? sf.getString("short_name") : shortProtectedName(name))
                    .setMinZoom(Math.max(protectedMinZoom(sf, protectedKind), labelZoom))
                    .setPointLabelGridSizeAndLimit(13, 64, 1);
            }
        }
    }

    private static String landcoverKind(SourceFeature sf) {
        for (String key : LANDCOVER_KEYS) {
            Object value = sf.getTag(key);
            if (value != null) {
                String kind = LANDCOVER.get(key + "=" + value);
                if (kind != null) {
                    return kind;
                }
            }
        }
        return null;
    }

    /** Usual Czech abbreviations at the start of a name, e.g. "přírodní rezervace Koda" -> "PR Koda". */
    private static final List<String[]> PROTECTED_ABBREVIATIONS = List.of(
        new String[] {"národní přírodní rezervace ", "NPR "},
        new String[] {"přírodní rezervace ", "PR "},
        new String[] {"národní přírodní památka ", "NPP "},
        new String[] {"přírodní památka ", "PP "},
        new String[] {"chráněná krajinná oblast ", "CHKO "},
        new String[] {"národní park ", "NP "},
        new String[] {"vojenský újezd ", "VÚ "}
    );

    static String shortProtectedName(String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        for (String[] abbreviation : PROTECTED_ABBREVIATIONS) {
            if (lower.startsWith(abbreviation[0])) {
                return abbreviation[1] + name.substring(abbreviation[0].length());
            }
        }
        return name;
    }

    private static int protectedMinZoom(SourceFeature sf, String kind) {
        return switch (kind) {
            case "reserve" -> 11;
            // Training areas (vojenské újezdy) are large; barracks and ranges are small.
            case "military" -> sf.hasTag("military", "training_area") ? 8 : 12;
            default -> 7;
        };
    }

    private static String protectedKind(SourceFeature sf) {
        if (sf.hasTag("landuse", "military") || sf.hasTag("military", "training_area", "danger_area")) {
            return "military";
        }
        if (sf.hasTag("boundary", "national_park")) {
            return "national_park";
        }
        if (sf.hasTag("boundary", "protected_area")) {
            String cls = sf.getString("protect_class", "");
            return switch (cls) {
                case "2" -> "national_park";
                case "5" -> "landscape";
                // 3: natural monuments (PP, NPP).
                case "1", "1a", "1b", "3", "4" -> "reserve";
                default -> null;
            };
        }
        if (sf.hasTag("leisure", "nature_reserve")) {
            return "reserve";
        }
        return null;
    }

    private void processLine(SourceFeature sf, FeatureCollector features) {
        // A way can be both a road and a railway: tram tracks in a street or a shared tram and bus lane
        // (highway=service + railway=tram). It is drawn as both.
        String highway = sf.getString("highway");
        if (highway != null) {
            processRoad(sf, features, highway);
        }
        String railway = sf.getString("railway");
        if (railway != null) {
            processRail(sf, features, railway);
        }
        if (highway != null || railway != null) {
            return;
        }
        String waterway = sf.getString("waterway");
        if (waterway != null) {
            processWaterway(sf, features, waterway);
            return;
        }
        processCliff(sf, features);
    }

    /**
     * Cliffs and steep banks. In OSM the lower side is on the right of the way direction, so these lines keep
     * their direction: they are not merged in {@link #postProcessLayerFeatures}.
     */
    private void processCliff(SourceFeature sf, FeatureCollector features) {
        String kind;
        if (sf.hasTag("natural", "cliff")) {
            kind = "cliff";
        } else if (sf.hasTag("natural", "earth_bank") || sf.hasTag("man_made", "embankment")) {
            kind = "bank";
        } else {
            return;
        }
        features.line("cliffs")
            .setAttr("kind", kind)
            .setMinZoom(kind.equals("cliff") ? 13 : 14)
            .setMinPixelSize(0);
    }

    private void processRoad(SourceFeature sf, FeatureCollector features, String highway) {
        RoadClass road = ROADS.get(highway);
        if (road == null) {
            return;
        }
        // Skip details that only add size: sidewalks, parking aisles, driveways. Private service roads
        // and pedestrian areas are skipped too. Tracks and paths without access on foot are kept with
        // access=no, so walkers see where they must not go.
        boolean noFoot = noFootAccess(sf);
        if (sf.hasTag("footway", "sidewalk") || sf.hasTag("service", "parking_aisle", "driveway")
            || sf.hasTag("area", "yes") || noFoot && road.rank == 3) {
            return;
        }
        // Marked pedestrian crossings are their own kind; unmarked ones are skipped.
        boolean crossing = sf.hasTag("footway", "crossing");
        if (crossing && (sf.hasTag("crossing", "unmarked", "no") || sf.hasTag("crossing:markings", "no"))) {
            return;
        }
        String kind = crossing ? "crossing" : road.kind;
        int minZoom = crossing ? 14 : road.minZoom;
        if (road.kind.equals("track") && sf.hasTag("tracktype", "grade1", "grade2")) {
            minZoom = 12;
        }
        var feature = features.line("roads")
            .setAttr("kind", kind)
            .setMinZoom(minZoom)
            .setSortKey(layer(sf) * 10 + road.rank)
            .setMinPixelSize(0);
        if (highway.endsWith("_link")) {
            feature.setAttr("link", 1);
        }
        if (road.kind.equals("track")) {
            String grade = sf.getString("tracktype");
            if (grade != null && grade.startsWith("grade")) {
                feature.setAttrWithMinzoom("grade", Parse.parseIntOrNull(grade.substring(5)), 13);
            }
        }
        String surface = sf.getString("surface");
        if (road.rank == 1 && !crossing && surface != null && PAVED_SURFACES.contains(surface)) {
            feature.setAttrWithMinzoom("paved", 1, 14);
        }
        if (noFoot && road.rank < 3) {
            feature.setAttrWithMinzoom("access", "no", 13);
        }
        setStructure(sf, feature, 12);
        if (road.rank >= 5) {
            feature.setAttrWithMinzoom("ref", sf.getString("ref"), 10);
        }
        if (road.rank >= 3) {
            // The tiles end at zoom 14, so names of minor streets must start there at the latest.
            feature.setAttrWithMinzoom("name", sf.getString("name"), road.rank >= 5 ? 13 : 14);
        }
    }

    /** True when walkers must not use the way: foot=no/private, or access=no/private without a foot tag. */
    private static boolean noFootAccess(SourceFeature sf) {
        String foot = sf.getString("foot");
        String value = foot != null ? foot : sf.getString("access");
        return "no".equals(value) || "private".equals(value);
    }

    private void processRail(SourceFeature sf, FeatureCollector features, String railway) {
        String kind = switch (railway) {
            case "rail" -> "rail";
            case "narrow_gauge", "light_rail", "funicular" -> "narrow";
            case "tram" -> "tram";
            default -> null;
        };
        if (kind == null) {
            return;
        }
        boolean service = sf.hasTag("service");
        int minZoom = switch (kind) {
            case "rail" -> service ? 13 : 8;
            case "narrow" -> 11;
            default -> 13;
        };
        var feature = features.line("rail")
            .setAttr("kind", kind)
            .setMinZoom(minZoom)
            .setSortKey(layer(sf));
        if (service) {
            feature.setAttr("service", 1);
        }
        if (kind.equals("tram")) {
            // Only for mergeParallelTram(), which removes it again.
            try {
                feature.setAttr(TRAM_LENGTH, sf.length());
            } catch (GeometryException e) {
                feature.setAttr(TRAM_LENGTH, 0.0);
            }
        }
        setStructure(sf, feature, 12);
    }

    private void processWaterway(SourceFeature sf, FeatureCollector features, String waterway) {
        int minZoom = switch (waterway) {
            case "river" -> 8;
            case "canal" -> 10;
            case "stream" -> 12;
            case "ditch", "drain" -> 14;
            default -> -1;
        };
        if (minZoom < 0) {
            return;
        }
        String kind = waterway.equals("river") || waterway.equals("canal") ? "river" : "stream";
        var feature = features.line("waterway")
            .setAttr("kind", kind)
            .setMinZoom(minZoom);
        if (sf.hasTag("intermittent", "yes")) {
            feature.setAttr("intermittent", 1);
        }
        if (sf.hasTag("tunnel", "culvert", "yes")) {
            feature.setAttr("tunnel", 1);
        }
        feature.setAttrWithMinzoom("name", sf.getString("name"), kind.equals("river") ? 12 : 14);
    }

    private void processBoundary(SourceFeature sf, FeatureCollector features) {
        int level = Integer.MAX_VALUE;
        for (var member : sf.relationInfo(AdminInfo.class)) {
            level = Math.min(level, member.relation().adminLevel());
        }
        if (level == Integer.MAX_VALUE) {
            return;
        }
        features.line("boundaries")
            .setAttr("level", level)
            .setMinZoom(level == 2 ? 0 : 7);
    }

    private void processPoint(SourceFeature sf, FeatureCollector features) {
        String place = sf.getString("place");
        String name = sf.getString("name");
        if (place != null && name != null) {
            Integer minZoom = PLACE_MINZOOM.get(place);
            if (minZoom == null) {
                return;
            }
            Long population = Parse.parseLongOrNull(sf.getString("population"));
            long pop = population == null ? 0 : population;
            if (place.equals("city") && pop < 100_000) {
                minZoom = 6;
            }
            features.point("places")
                .setAttr("kind", place)
                .setAttr("name", name)
                .setMinZoom(minZoom)
                .setSortKeyDescending((int) Math.min(pop / 100, 100_000))
                .setPointLabelGridSizeAndLimit(12, 32, 4);
            return;
        }
        // Rocks and big stones: terrain features like peaks. Named ones from zoom 13, others from 15.
        // Single rocks and climbing towers are often natural=cliff points.
        if (sf.hasTag("natural", "rock", "stone", "cliff")) {
            features.point("rocks")
                .setAttr("name", name)
                .setMinZoom(name != null ? 13 : 15)
                .setSortKeyDescending(name != null ? 1 : 0)
                .setPointLabelGridSizeAndLimit(13, 32, 2);
            return;
        }
        if (sf.hasTag("natural", "peak") && name != null) {
            Double ele = Parse.parseDoubleOrNull(sf.getString("ele"));
            int e = ele == null ? 0 : (int) Math.round(ele);
            features.point("peaks")
                .setAttr("name", name)
                .setAttr("ele", e > 0 ? e : null)
                .setMinZoom(e >= 1000 ? 10 : 12)
                .setSortKeyDescending(e)
                .setPointLabelGridSizeAndLimit(13, 64, 1);
        }
    }

    private static void setStructure(SourceFeature sf, FeatureCollector.Feature feature, int minZoom) {
        if (sf.hasTag("bridge") && !sf.hasTag("bridge", "no")) {
            feature.setAttrWithMinzoom("bridge", 1, minZoom);
        } else if (sf.hasTag("tunnel") && !sf.hasTag("tunnel", "no")) {
            feature.setAttrWithMinzoom("tunnel", 1, minZoom);
        }
    }

    private static int layer(SourceFeature sf) {
        Integer layer = Parse.parseIntOrNull(sf.getString("layer"));
        return layer == null ? 0 : Math.max(-5, Math.min(5, layer));
    }

    @Override
    public List<VectorTile.Feature> postProcessLayerFeatures(String layer, int zoom, List<VectorTile.Feature> items)
        throws GeometryException {
        return switch (layer) {
            // Zoom 14 is shown up to zoom 20: less simplification there, so tram curves stay round.
            case "rail" -> FeatureMerge.mergeLineStrings(mergeParallelTram(items, zoom), zoom < 13 ? 0.5 : 0,
                zoom < 14 ? 0.25 : 1.0 / 16, 4);
            case "roads", "waterway", "boundaries" ->
                FeatureMerge.mergeLineStrings(items, zoom < 13 ? 0.5 : 0, 0.25, 4);
            // Union only. mergeNearbyPolygons() would join close areas with bridges and make wedge artifacts.
            case "landcover", "water" -> zoom < 13
                ? FeatureMerge.mergeOverlappingPolygons(items, 1)
                : FeatureMerge.mergeMultiPolygon(items);
            case "buildings" -> zoom < 14
                ? FeatureMerge.mergeNearbyPolygons(items, 4, 4, 0.75, 4)
                : FeatureMerge.mergeMultiPolygon(items);
            default -> items;
        };
    }

    /** Distance in metres up to which two parallel tram tracks count as one line. */
    private static final double TRAM_TRACK_DISTANCE = 8;

    /**
     * Attribute with the length of the whole tram way. The order of the tracks must not depend on the tile:
     * with lengths clipped to the tile, neighbouring tiles keep different tracks and the line jumps at the
     * tile edge.
     */
    private static final String TRAM_LENGTH = "_length";

    /** Largest angle between two tram tracks that still count as parallel. */
    private static final double TRAM_PARALLEL_COS = Math.cos(Math.toRadians(25));

    private static final GeometryFactory GEOMETRY_FACTORY = new GeometryFactory();

    /** Tram ways with the same attributes joined end to end; {@code longest} is the longest of the ways. */
    private record TramLine(Map<String, Object> attrs, LineString line, VectorTile.Feature longest) {}

    /** Longer ways first; ways of the same length by id, so the order is the same in all tiles. */
    private static final Comparator<VectorTile.Feature> LONGEST_WAY_FIRST =
        Comparator.comparingDouble((VectorTile.Feature f) -> -wayLength(f)).thenComparingLong(VectorTile.Feature::id);

    /**
     * Draw a double tram track as one line, as on mapy.cz. Ways are joined end to end first. Then, from the
     * line with the longest way down, each line is snapped onto the lines already kept wherever it runs
     * parallel to them within {@link #TRAM_TRACK_DISTANCE}; the snapped parts are dropped. The remaining parts
     * start and end on the kept lines with a slanted transition, so switches and junction curves stay
     * connected. Crossing tracks and curves are not parallel, so they stay. Geometries are in tile pixels
     * (256 per tile).
     */
    static List<VectorTile.Feature> mergeParallelTram(List<VectorTile.Feature> items, int zoom)
        throws GeometryException {
        double metresPerPixel = 40_075_016.686 * Math.cos(Math.toRadians(49.8)) / (256.0 * (1 << zoom));
        double distance = TRAM_TRACK_DISTANCE / metresPerPixel;
        List<VectorTile.Feature> result = new ArrayList<>();
        Map<Map<String, Object>, List<VectorTile.Feature>> groups = new LinkedHashMap<>();
        for (VectorTile.Feature item : items) {
            if ("tram".equals(item.tags().get("kind"))) {
                Map<String, Object> attrs = new HashMap<>(item.tags());
                attrs.remove(TRAM_LENGTH);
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
        // Segments of the kept lines. A quadtree, because segments are added after queries.
        Quadtree kept = new Quadtree();
        // Snapped position of each snapped vertex, to connect loose ends of other lines.
        Map<Coordinate, Coordinate> snappedAt = new HashMap<>();
        List<List<LineString>> partsOfLines = new ArrayList<>();
        for (TramLine line : lines) {
            // Dense vertices, so the snapping follows the kept line.
            Geometry dense = Densifier.densify(line.line(), distance / 2);
            List<LineString> parts = new ArrayList<>();
            if (dense instanceof LineString ls && ls.getNumPoints() >= 2) {
                snapToKept(ls.getCoordinates(), kept, distance, parts, snappedAt);
            }
            for (LineString part : parts) {
                Coordinate[] cs = part.getCoordinates();
                for (int i = 1; i < cs.length; i++) {
                    kept.insert(new Envelope(cs[i - 1], cs[i]), new LineSegment(cs[i - 1], cs[i]));
                }
            }
            partsOfLines.add(parts);
        }
        for (int i = 0; i < lines.size(); i++) {
            List<LineString> parts = partsOfLines.get(i);
            if (parts.isEmpty()) {
                continue;
            }
            parts.replaceAll(part -> connectLooseEnds(part, snappedAt));
            // Remove the dense vertices again: 1/16 px is the tile precision.
            Geometry merged = DouglasPeuckerSimplifier.simplify(GEOMETRY_FACTORY.buildGeometry(parts), 1.0 / 16);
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
        return feature.tags().get(TRAM_LENGTH) instanceof Number length ? length.doubleValue() : 0;
    }

    /**
     * Snap a line onto the kept lines and add the parts that are not snapped to {@code parts}. A part that
     * starts or ends on a kept line joins it at a slant: the joint is moved along the kept line by twice
     * the gap, so there is no sharp step.
     */
    private static void snapToKept(Coordinate[] cs, Quadtree kept, double distance, List<LineString> parts,
        Map<Coordinate, Coordinate> snappedAt) {
        int n = cs.length;
        Coordinate[] moved = new Coordinate[n];
        boolean[] snapped = new boolean[n];
        for (int i = 0; i < n; i++) {
            Coordinate before = cs[Math.max(0, i - 1)];
            Coordinate after = cs[Math.min(n - 1, i + 1)];
            Coordinate nearest = nearestParallel(cs[i], before, after, kept, distance);
            snapped[i] = nearest != null;
            moved[i] = snapped[i] ? nearest : cs[i];
            if (snapped[i]) {
                snappedAt.putIfAbsent(cs[i], nearest);
            }
        }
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
            parts.add(GEOMETRY_FACTORY.createLineString(part.toArray(Coordinate[]::new)));
            a = b;
        }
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
     * Connect the ends of a part to the kept line when another line snapped the same vertex away, for
     * example the rest of a track at a switch.
     */
    private static LineString connectLooseEnds(LineString part, Map<Coordinate, Coordinate> snappedAt) {
        List<Coordinate> cs = new ArrayList<>(List.of(part.getCoordinates()));
        Coordinate start = snappedAt.get(cs.get(0));
        Coordinate end = snappedAt.get(cs.get(cs.size() - 1));
        if (start == null && end == null) {
            return part;
        }
        if (start != null && !start.equals2D(cs.get(0))) {
            cs.add(0, start);
        }
        if (end != null && !end.equals2D(cs.get(cs.size() - 1))) {
            cs.add(end);
        }
        return GEOMETRY_FACTORY.createLineString(cs.toArray(Coordinate[]::new));
    }

    /**
     * Nearest point on a kept track that runs parallel to the direction {@code before} → {@code after}
     * within {@code distance} of {@code point}, or null.
     */
    private static Coordinate nearestParallel(Coordinate point, Coordinate before, Coordinate after, Quadtree kept,
        double distance) {
        double dx = after.x - before.x;
        double dy = after.y - before.y;
        double length = Math.hypot(dx, dy);
        if (length == 0) {
            return null;
        }
        Envelope search = new Envelope(point);
        search.expandBy(distance);
        Coordinate best = null;
        double bestDistance = distance;
        for (Object item : kept.query(search)) {
            LineSegment segment = (LineSegment) item;
            double d = segment.distance(point);
            if (d > bestDistance || segment.getLength() == 0) {
                continue;
            }
            double cos = Math.abs(dx * (segment.p1.x - segment.p0.x) + dy * (segment.p1.y - segment.p0.y))
                / (length * segment.getLength());
            if (cos >= TRAM_PARALLEL_COS) {
                best = segment.closestPoint(point);
                bestDistance = d;
            }
        }
        return best;
    }

    @Override
    public String name() {
        return "Czech Tourist Map - base";
    }

    @Override
    public String description() {
        return "Base map of the Czech Republic without POIs";
    }

    @Override
    public String attribution() {
        return OSM_ATTRIBUTION;
    }
}
