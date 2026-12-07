package cn.routeplanner;

import com.graphhopper.GraphHopper;
import com.graphhopper.GraphHopperConfig;
import com.graphhopper.config.LMProfile;
import com.graphhopper.config.Profile;
import com.graphhopper.routing.WeightingFactory;
import com.graphhopper.util.CustomModel;
import com.graphhopper.util.GHUtility;
import com.graphhopper.util.PMap;
import com.graphhopper.util.TurnCostsConfig;
import com.graphhopper.util.EdgeIteratorState;
import com.graphhopper.util.Parameters;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Component;

import static cn.routeplanner.RoutingModel.Position;

@Component
final class RoadGraph {
    static final String PROFILE = "car";
    static final String REQUEST_WEIGHTING = "routeplanner.weighting";
    private static final String CACHE_VERSION = "graphhopper-11.1-road-v1";
    private static final String ENCODED_VALUES = String.join(",",
            "car_access", "car_average_speed", "road_access", "road_class", "road_environment",
            "surface", "toll", "max_height", "max_width", "max_length", "max_weight", "max_axle_load", "hgv", "hazmat");
    private final RequestGraphHopper hopper;

    RoadGraph(RouteConfig config) throws IOException {
        var road = config.graphhopper();
        if (road == null || road.osmPath() == null || road.osmPath().isBlank()) {
            hopper = null;
            return;
        }
        Path pbf = Path.of(road.osmPath()).toAbsolutePath().normalize();
        if (!Files.isRegularFile(pbf) || !Files.isReadable(pbf)) throw new IOException("无法读取 OSM PBF: " + pbf);
        if (road.cacheDirectory() == null || road.cacheDirectory().isBlank()) {
            throw new IllegalArgumentException("route.graphhopper.cache-directory 未配置");
        }
        String storage = road.storage();
        if (!"RAM_STORE".equals(storage) && !"MMAP".equals(storage)) {
            throw new IllegalArgumentException("route.graphhopper.storage 必须为 RAM_STORE 或 MMAP");
        }
        Path cacheRoot = Path.of(road.cacheDirectory()).toAbsolutePath().normalize();
        Files.createDirectories(cacheRoot);
        var profile = new Profile(PROFILE).setCustomModel(GHUtility.loadCustomModelFromJar("car.json"))
                .setTurnCostsConfig(new TurnCostsConfig(List.of("motorcar", "motor_vehicle"), 60));
        var elevation = road.elevation();
        boolean useElevation = elevation != null && elevation.provider() != null
                && !elevation.provider().isBlank() && !"noop".equals(elevation.provider());
        String elevationIdentity = useElevation
                ? String.join("|", elevation.provider(), String.valueOf(elevation.baseUrl()),
                        String.valueOf(elevation.interpolate()), String.valueOf(elevation.samplingMeters()))
                : "";
        var parameters = new GraphHopperConfig().setProfiles(List.of(profile))
                .putObject("datareader.file", pbf.toString())
                .putObject("datareader.preferred_language", "zh")
                .putObject("graph.location", cacheRoot.resolve(cacheName(pbf, road.minNetworkSize(), elevationIdentity)).toString())
                .putObject("graph.dataaccess.default_type", storage)
                .putObject("graph.encoded_values", useElevation ? ENCODED_VALUES + ",average_slope,max_slope" : ENCODED_VALUES)
                .putObject("import.osm.ignored_highways", "footway,construction,cycleway,path,steps,proposed")
                .putObject("prepare.min_network_size", road.minNetworkSize())
                .putObject("index.max_region_search", road.snapSearchRings() == null ? 40 : road.snapSearchRings())
                .putObject("routing.max_visited_nodes", config.search().maxVisitedStates())
                .putObject("routing.timeout_ms", config.search().timeoutMs());
        if (useElevation) configureElevation(parameters, elevation);
        if (road.landmarksEnabled()) {
            parameters.setLMProfiles(List.of(new LMProfile(PROFILE)))
                    .putObject("prepare.lm.landmarks", 12)
                    .putObject("routing.lm.active_landmarks", 6);
        }
        var graph = new RequestGraphHopper();
        try {
            graph.init(parameters).importOrLoad();
            if (road.landmarksEnabled() && Boolean.TRUE.equals(road.avoidHighwaysLandmarksEnabled())) {
                graph.avoidHighways = RoadLandmarks.open(graph, storage, RoadLandmarks.Kind.AVOID_HIGHWAYS);
            }
            if (road.landmarksEnabled() && Boolean.TRUE.equals(road.distanceLandmarksEnabled())) {
                graph.distance = RoadLandmarks.open(graph, storage, RoadLandmarks.Kind.DISTANCE);
            }
            hopper = graph;
        } catch (RuntimeException | IOException ex) {
            graph.close();
            throw ex;
        }
    }

    private static void configureElevation(GraphHopperConfig parameters, RouteConfig.Elevation elevation) throws IOException {
        if (!java.util.Set.of("srtm", "cgiar", "hgt", "srtmgl1", "gmted", "multi", "skadi").contains(elevation.provider())) {
            throw new IllegalArgumentException("高程提供器配置无效: " + elevation.provider());
        }
        if (elevation.cacheDirectory() == null || elevation.cacheDirectory().isBlank()) {
            throw new IllegalArgumentException("启用高程时必须配置高程缓存目录");
        }
        Path cache = Path.of(elevation.cacheDirectory()).toAbsolutePath().normalize();
        Files.createDirectories(cache);
        parameters.putObject("graph.elevation.provider", elevation.provider())
                .putObject("graph.elevation.cache_dir", cache.toString())
                .putObject("graph.elevation.interpolate", Boolean.TRUE.equals(elevation.interpolate()) ? "bilinear" : "none");
        if (elevation.baseUrl() != null && !elevation.baseUrl().isBlank()) {
            parameters.putObject("graph.elevation.base_url", elevation.baseUrl());
        }
        if (elevation.samplingMeters() != null) {
            double distance = elevation.samplingMeters();
            if (!Double.isFinite(distance) || distance < 25 || distance > 2000) {
                throw new IllegalArgumentException("高程采样距离必须为 25 到 2000 米");
            }
            parameters.putObject("graph.elevation.long_edge_sampling_distance", distance)
                    .putObject("graph.elevation.way_point_max_distance", 3);
        }
    }

    boolean available() { return hopper != null; }
    boolean hasElevation() { return available() && hopper.hasElevation(); }
    GraphHopper hopper() { return hopper; }
    boolean hasDistanceLandmarks() { return hopper != null && hopper.distance != null; }

    record NamedRoad(String name, String ref, double distanceKm) {}

    NamedRoad nearestNamedRoad(Position position, double radiusKm) {
        if (!available()) return null;
        var snap = hopper.getLocationIndex().findClosest(position.lat(), position.lon(),
                edge -> !edge.getName().isBlank() || !streetRef(edge).isBlank());
        if (!snap.isValid()) return null;
        var point = snap.getSnappedPoint();
        double distanceKm = Geo.km(position, new Position(point.lon, point.lat));
        if (distanceKm > radiusKm) return null;
        var edge = snap.getClosestEdge();
        return new NamedRoad(edge.getName(), streetRef(edge), distanceKm);
    }

    private static String streetRef(EdgeIteratorState edge) {
        return edge.getValue(Parameters.Details.STREET_REF) instanceof String ref ? ref : "";
    }

    @PreDestroy
    void close() {
        if (hopper != null) hopper.close();
    }

    private static String cacheName(Path pbf, int minNetworkSize, String elevation) throws IOException {
        String identity = CACHE_VERSION + "|" + pbf + "|" + Files.size(pbf) + "|"
                + Files.getLastModifiedTime(pbf) + "|" + minNetworkSize;
        if (!elevation.isEmpty()) identity += "|elevation-v1|" + elevation;
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            return "road-" + HexFormat.of().formatHex(hash, 0, 8);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class RequestGraphHopper extends GraphHopper {
        private RoadLandmarks.Index avoidHighways;
        private RoadLandmarks.Index distance;

        @Override
        protected com.graphhopper.routing.Router doCreateRouter(com.graphhopper.storage.BaseGraph baseGraph,
                com.graphhopper.routing.util.EncodingManager encodingManager, com.graphhopper.storage.index.LocationIndex locationIndex,
                java.util.Map<String, Profile> profiles, com.graphhopper.util.details.PathDetailsBuilderFactory details,
                com.graphhopper.util.TranslationMap translations, com.graphhopper.routing.RouterConfig routerConfig,
                WeightingFactory weightingFactory, java.util.Map<String, com.graphhopper.storage.RoutingCHGraph> chGraphs,
                java.util.Map<String, com.graphhopper.routing.lm.LandmarkStorage> landmarks) {
            return new com.graphhopper.routing.Router(baseGraph, encodingManager, locationIndex, profiles, details,
                    translations, routerConfig, weightingFactory, chGraphs, landmarks) {
                @Override
                protected Solver createLMSolver(com.graphhopper.GHRequest request, java.util.Map<String, Profile> profiles,
                        com.graphhopper.routing.RouterConfig config, com.graphhopper.routing.util.EncodingManager lookup,
                        WeightingFactory factory, com.graphhopper.storage.BaseGraph graph,
                        com.graphhopper.storage.index.LocationIndex index,
                        java.util.Map<String, com.graphhopper.routing.lm.LandmarkStorage> normal) {
                    var weighting = request.getHints().getObject(REQUEST_WEIGHTING, (com.graphhopper.routing.weighting.Weighting) null);
                    RoadLandmarks.Index specialized = null;
                    if (weighting instanceof OsmRoadWeighting road) {
                        if (road.usesDistanceLandmarks()) specialized = distance;
                        else if (road.avoidsHighways()) specialized = avoidHighways;
                    }
                    if (specialized == null) return super.createLMSolver(request, profiles, config, lookup, factory, graph, index, normal);
                    int landmarkCount = specialized.storage().getLandmarkCount();
                    int defaultActive = specialized == distance ? landmarkCount : 6;
                    request.putHint("lm.active_landmarks", Math.min(request.getHints().getInt("lm.active_landmarks", defaultActive),
                            landmarkCount));
                    return super.createLMSolver(request, profiles, config, lookup, factory, graph, index,
                            java.util.Map.of(PROFILE, specialized.storage()));
                }
            };
        }

        @Override
        public void close() {
            if (avoidHighways != null) { avoidHighways.close(); avoidHighways = null; }
            if (distance != null) { distance.close(); distance = null; }
            super.close();
        }

        @Override
        protected WeightingFactory createWeightingFactory() {
            var factory = super.createWeightingFactory();
            return (profile, hints, disableTurnCosts) -> {
                var custom = hints.getObject(REQUEST_WEIGHTING, (com.graphhopper.routing.weighting.Weighting) null);
                if (custom != null) return custom;
                if (disableTurnCosts) {
                    // Landmarks use pure travel time in seconds as their lower bound.
                    var lowerBound = new PMap(hints).putObject(CustomModel.KEY, new CustomModel().setDistanceInfluence(0.0));
                    return factory.createWeighting(profile, lowerBound, true);
                }
                return factory.createWeighting(profile, hints, false);
            };
        }
    }
}
