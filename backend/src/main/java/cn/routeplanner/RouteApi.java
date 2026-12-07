package cn.routeplanner;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import static cn.routeplanner.RoutingModel.*;

@RestController
@RequestMapping("/api")
class RouteApi {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RouteApi.class);
    private static final double NEARBY_ROAD_KM = 0.25;
    private static final double NEARBY_PLACE_KM = 30;

    private final NetworkGraph graph;
    private final RoutePlanner planner;
    private final RoadGraph road;
    private final RoadPlaces roadPlaces;
    private final OsmRoadPlanner osmPlanner;
    private final MixedRoutePlanner mixedPlanner;
    private final WaterRoutePlanner waterPlanner;
    private final RouteConfig config;
    private final MapAssets assets;

    RouteApi(NetworkGraph graph, RoutePlanner planner, RoadGraph road, RoadPlaces roadPlaces,
             OsmRoadPlanner osmPlanner, MixedRoutePlanner mixedPlanner, WaterRoutePlanner waterPlanner, RouteConfig config, MapAssets assets) {
        this.graph = graph;
        this.planner = planner;
        this.road = road;
        this.roadPlaces = roadPlaces;
        this.osmPlanner = osmPlanner;
        this.mixedPlanner = mixedPlanner;
        this.waterPlanner = waterPlanner;
        this.config = config;
        this.assets = assets;
    }

    record NetworkInfo(String dataset, int nodes, int edges, Set<Mode> modes, Map<Mode, Integer> edgeCounts, String roadEngine, boolean roadTransferReady, boolean elevation) {}
    record SearchInfo(int maxStops, int maxAreas, int maxAreaVertices, Map<Mode, Double> defaultSnapKm, boolean requireMarkedWaterways, boolean openWater) {}
    record PublicConfig(NetworkInfo network, MapAssets.MapInfo map, SearchInfo search, List<Place> roadExample,
                        Map<Mode, List<Place>> modeExamples) {}
    record Place(String id, String name, Mode mode, Position position) {}
    record NearbyPlace(String name, Mode mode, double distanceKm) {}
    record ReverseLocation(RoadGraph.NamedRoad road, NearbyPlace place) {}
    record DemoLink(Mode mode, List<Position> geometry) {}
    record DemoOverview(List<Place> places, List<DemoLink> links) {}

    @GetMapping("/map/demo")
    DemoOverview demo() {
        if (!graph.dataset.equals("DEMO")) return new DemoOverview(List.of(), List.of());
        var places = graph.find("", Mode.ROAD, 100);
        return new DemoOverview(
                places.stream().map(n -> new Place(n.id(), n.name(), n.mode(), n.position())).toList(),
                graph.demoEdges().stream().map(e -> new DemoLink(e.mode(), e.geometry())).toList());
    }

    @GetMapping("/health")
    ResponseEntity<NetworkInfo> health() {
        return ResponseEntity.status((graph.edgeCount > 0 || road.available()) ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .cacheControl(CacheControl.noStore()).body(networkInfo());
    }

    @GetMapping("/config")
    PublicConfig configuration() {
        var search = config.search();
        return new PublicConfig(networkInfo(), assets.info(), new SearchInfo(search.maxStops(), search.maxAreas(),
                search.maxAreaVertices(), search.defaultSnapKm(), Boolean.TRUE.equals(search.requireMarkedWaterways()), waterPlanner.available()),
                roadExample(), modeExamples());
    }

    @GetMapping("/nodes")
    List<Place> find(@RequestParam(defaultValue = "") String q, @RequestParam(required = false) Mode mode,
                     @RequestParam(defaultValue = "15") int limit) {
        if (limit < 1 || limit > 100 || q.length() > 160 || mode == Mode.TRANSFER) {
            throw RouteException.bad("节点查询参数无效");
        }
        var result = new ArrayList<Place>();
        if (road.available() && (mode == null || mode == Mode.ROAD)) {
            roadPlaces.find(q, limit).forEach(p -> result.add(roadPlace(p)));
        }
        if (result.size() < limit) {
            graph.find(q, mode, limit).stream()
                    .filter(n -> !road.available() || n.mode() != Mode.ROAD)
                    .limit(limit - result.size())
                    .forEach(n -> result.add(new Place(n.id(), n.name(), n.mode(), n.position())));
        }
        return result;
    }

    @GetMapping("/map/reverse")
    ReverseLocation reverse(@RequestParam double lon, @RequestParam double lat,
                            @RequestParam(required = false) Set<Mode> modes) {
        if (!Geo.valid(lon, lat)) throw RouteException.bad("请输入有效的经度和纬度。");
        var point = new Position(lon, lat);
        var selected = modes == null ? networkInfo().modes() : SearchOptions.modes(modes, false);
        var nearbyRoad = selected.contains(Mode.ROAD) ? road.nearestNamedRoad(point, NEARBY_ROAD_KM) : null;
        return new ReverseLocation(nearbyRoad, nearbyPlace(point, selected));
    }

    private NearbyPlace nearbyPlace(Position point, Set<Mode> selected) {
        NearbyPlace closest = null;
        if (selected.contains(Mode.ROAD) && road.available()) {
            var match = roadPlaces.nearest(point, NEARBY_PLACE_KM);
            if (match != null) closest = new NearbyPlace(match.place().name(), null, match.distanceKm());
        }
        for (Mode mode : selected) {
            if (mode == Mode.ROAD && road.available()) continue;
            double radius = config.search().defaultSnapKm().getOrDefault(mode, 5.0);
            var candidates = graph.nearest(point, mode, radius, 1, node -> !node.name().isBlank());
            if (candidates.isEmpty()) continue;
            var candidate = candidates.getFirst();
            if (closest == null || candidate.km() < closest.distanceKm()) {
                closest = new NearbyPlace(candidate.node().name(), mode, candidate.km());
            }
        }
        return closest;
    }

    @PostMapping("/routes")
    Result route(@RequestBody Request request) {
        if (request == null) throw RouteException.bad("请求不能为空");
        long start = System.nanoTime();
        try {
            Result result = calculate(request);
            LOG.info("Routing completed: modes={}, objective={}, stops={}, alternatives={}, avoidHighways={}, elapsedMs={}, visited={}, routes={}, warnings={}",
                    request.modes(), request.objective(), request.stops() == null ? 0 : request.stops().size(),
                    request.alternatives(), request.constraints() != null && Boolean.TRUE.equals(request.constraints().avoidHighways()),
                    (System.nanoTime() - start) / 1_000_000, result.visitedStates(), result.routes().size(), result.warnings());
            return result;
        } catch (RouteException error) {
            LOG.warn("Routing failed: modes={}, objective={}, stops={}, alternatives={}, avoidHighways={}, elapsedMs={}, code={}, reason={}",
                    request.modes(), request.objective(), request.stops() == null ? 0 : request.stops().size(),
                    request.alternatives(), request.constraints() != null && Boolean.TRUE.equals(request.constraints().avoidHighways()),
                    (System.nanoTime() - start) / 1_000_000, error.code, error.getMessage());
            throw error;
        }
    }

    private Result calculate(Request request) {
        if (Set.of(Mode.WATER).equals(request.modes())) return waterPlanner.plan(request);
        if (road.available() && (request.modes() == null || request.modes().equals(Set.of(Mode.ROAD)))) {
            return osmPlanner.plan(request);
        }
        if (road.available() && request.modes().contains(Mode.ROAD)) {
            if (!hasConfiguredRoadTransfers()) return mixedPlanner.plan(request);
            request = resolveCityStopsForMixedGraph(request);
        }
        return planner.plan(request);
    }

    private Request resolveCityStopsForMixedGraph(Request request) {
        if (request.stops() == null) return request;
        var stops = request.stops().stream().map(stop -> {
            if (stop == null || stop.nodeId() == null || stop.lon() != null || stop.lat() != null
                    || stop.modes() != null && !stop.modes().isEmpty() && !stop.modes().contains(Mode.ROAD)) return stop;
            var place = roadPlaces.get(stop.nodeId().strip());
            return place == null ? stop : new Stop(null, place.position().lon(), place.position().lat(), Set.of(Mode.ROAD));
        }).toList();
        return new Request(stops, request.modes(), request.objective(), request.weights(), request.constraints(),
                request.preferences(), request.avoidAreas(), request.snapRadiusKm(), request.snapCandidatesPerMode(),
                request.alternatives(), request.maxAlternativeOverlap(), request.legModes());
    }

    private Map<Mode, List<Place>> modeExamples() {
        var examples = new EnumMap<Mode, List<Place>>(Mode.class);
        if (config.network().exampleStopIds() == null) return examples;
        config.network().exampleStopIds().forEach((mode, ids) -> {
            if (ids == null || mode == Mode.ROAD || mode == Mode.TRANSFER) return;
            var nodes = ids.stream().map(graph::node).toList();
            if (nodes.size() >= 2 && nodes.stream().allMatch(node -> node != null && node.mode() == mode)) {
                examples.put(mode, nodes.stream().map(n -> new Place(n.id(), n.name(), n.mode(), n.position())).toList());
            }
        });
        return examples;
    }

    private List<Place> roadExample() {
        if (!road.available() || config.graphhopper().exampleStopIds() == null) return List.of();
        var points = config.graphhopper().exampleStopIds().stream().map(roadPlaces::get).toList();
        if (points.size() < 2 || points.stream().anyMatch(java.util.Objects::isNull)) return List.of();
        return points.stream().map(RouteApi::roadPlace).toList();
    }

    private static Place roadPlace(RoadPlaces.Place place) {
        return new Place(place.id(), place.name(), Mode.ROAD, place.position());
    }

    private boolean hasConfiguredRoadTransfers() {
        return graph.availableModes().contains(Mode.ROAD) && graph.edgeCounts.containsKey(Mode.TRANSFER);
    }

    private boolean roadTransferReady() {
        return hasConfiguredRoadTransfers()
                || road.available() && graph.availableModes().stream().anyMatch(mode -> mode != Mode.ROAD);
    }

    private NetworkInfo networkInfo() {
        if (!road.available()) {
            return new NetworkInfo(graph.dataset, graph.nodeCount, graph.edgeCount, graph.availableModes(), graph.edgeCounts,
                    graph.availableModes().contains(Mode.ROAD) ? "GRAPH" : "", roadTransferReady(), false);
        }
        var modes = graph.availableModes();
        modes.add(Mode.ROAD);
        var counts = new EnumMap<Mode, Integer>(Mode.class);
        counts.putAll(graph.edgeCounts);
        var osm = road.hopper().getBaseGraph();
        counts.merge(Mode.ROAD, osm.getEdges(), Integer::sum);
        return new NetworkInfo(OsmRoadPlanner.DATASET, graph.nodeCount + osm.getNodes(),
                counts.values().stream().mapToInt(Integer::intValue).sum(), modes, counts, "GRAPHHOPPER", roadTransferReady(), road.hasElevation());
    }
}

@RestControllerAdvice
class ApiErrors {
    record ErrorBody(String code, String message) {}

    @ExceptionHandler(RouteException.class)
    ResponseEntity<ErrorBody> routing(RouteException ex) {
        return ResponseEntity.status(ex.status).body(new ErrorBody(ex.code, ex.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ErrorBody> invalidInput() {
        return routing(RouteException.bad("请求格式无效，请检查 JSON、字段类型和枚举值。"));
    }
}
