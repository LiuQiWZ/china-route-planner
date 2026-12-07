package cn.routeplanner;

import com.graphhopper.GHRequest;
import com.graphhopper.GHResponse;
import com.graphhopper.ResponsePath;
import com.graphhopper.util.Parameters;
import com.graphhopper.util.PointList;
import com.graphhopper.util.details.PathDetail;
import com.graphhopper.util.exceptions.MaximumNodesExceededException;
import com.graphhopper.util.exceptions.PointNotFoundException;
import com.graphhopper.util.exceptions.PointOutOfBoundsException;
import com.graphhopper.util.shapes.GHPoint;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import static cn.routeplanner.RoutingModel.*;

@Service
final class OsmRoadPlanner {
    static final String DATASET = "OSM";
    private final RoadGraph road;
    private final RoadPlaces places;
    private final RouteConfig.Search settings;
    private final RouteConfig.GraphHopper rates;
    private final Semaphore permits;

    OsmRoadPlanner(RoadGraph road, RoadPlaces places, RouteConfig config) {
        this.road = road;
        this.places = places;
        settings = config.search();
        rates = config.graphhopper();
        permits = new Semaphore(settings.concurrentSearches());
        if (road.available()) {
            for (double value : new double[]{rates.pricePerKm(), rates.tollPerKm(), rates.carbonKgPerKm(), rates.riskPerKm()}) {
                validateRate(value);
            }
            if (rates.riskByRoadClass() != null) rates.riskByRoadClass().values().forEach(OsmRoadPlanner::validateRate);
        }
    }

    private static void validateRate(Double value) {
        if (value == null || !Double.isFinite(value) || value < 0 || value > 10000) {
            throw new IllegalArgumentException("公路估算参数必须在 0 到 10000 之间");
        }
    }

    Result plan(Request request) {
        return plan(request, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs()),
                settings.maxVisitedStates());
    }

    Result plan(Request request, long deadline, int stateLimit) {
        acquire(deadline, stateLimit);
        try {
            var budget = new Budget(deadline, stateLimit);
            return alternatives(primary(request, budget), budget);
        } finally {
            permits.release();
        }
    }

    AlternativeSearch startAlternatives(Request request, long deadline, int stateLimit) {
        acquire(deadline, stateLimit);
        try {
            return primary(request, new Budget(deadline, stateLimit));
        } finally {
            permits.release();
        }
    }

    Result finishAlternatives(AlternativeSearch search, long deadline, int stateLimit) {
        acquire(deadline, stateLimit);
        try {
            return alternatives(search, new Budget(deadline, stateLimit));
        } finally {
            permits.release();
        }
    }

    private void acquire(long deadline, int stateLimit) {
        if (System.nanoTime() >= deadline) throw RouteException.timeout("公路");
        if (stateLimit <= 0) throw RouteException.stateLimit("公路", stateLimit);
        if (!permits.tryAcquire()) {
            throw new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_BUSY", "公路搜索请求过多，请稍后重试。");
        }
    }

    private AlternativeSearch primary(Request request, Budget budget) {
        if (request.stops() == null || request.stops().size() < 2 || request.stops().size() > settings.maxStops()) {
            throw RouteException.bad("停靠点数量应在 2 到 " + settings.maxStops() + " 之间");
        }
        if (request.snapCandidatesPerMode() != null && request.snapCandidatesPerMode() != 1) {
            throw RouteException.bad("OSM 公路采用单个最近可通行路段，请将 snapCandidatesPerMode 留空或设为 1");
        }
        var options = new SearchOptions(request, settings);
        var stops = new ArrayList<StopPoint>(request.stops().size());
        for (int index = 0; index < request.stops().size(); index++) {
            stops.add(resolve(request.stops().get(index), options, index, request.stops().size()));
        }
        Candidate main = route(stops, options, Map.of(), budget);
        var warnings = new ArrayList<String>();
        warnings.add("公路距离来自 OSM，费用、碳排和风险按配置估算。");
        if (road.hasElevation()) warnings.add("路线高程来自地形模型，桥隧标高和坡度为估算。");
        return new AlternativeSearch(stops, options, main, List.copyOf(warnings), budget.visited);
    }

    private Result alternatives(AlternativeSearch search, Budget budget) {
        var options = search.options();
        var warnings = new ArrayList<>(search.warnings());
        var used = new HashMap<Integer, Integer>();
        var accepted = new ArrayList<Candidate>();
        Candidate last = search.main();
        accepted.add(last);
        for (int attempt = 0; accepted.size() < options.alternatives && attempt < 2 * (options.alternatives - 1); attempt++) {
            for (Integer edge : last.distanceByEdge.keySet()) used.merge(edge, 1, Integer::sum);
            try {
                last = route(search.stops(), options, used, budget);
            } catch (RouteException ex) {
                if (!ex.code.equals("SEARCH_LIMIT") && !ex.code.equals("NO_ROUTE")) throw ex;
                if (ex.code.equals("SEARCH_LIMIT")) warnings.add("备选路线搜索达到限额，已返回当前结果。");
                break;
            }
            Candidate candidate = last;
            if (accepted.stream().allMatch(known -> overlap(known, candidate) <= options.maxOverlap
                    && !known.route.segments().equals(candidate.route.segments()))) {
                accepted.add(candidate);
            }
        }
        if (accepted.size() < options.alternatives) warnings.add("符合重合度和搜索限额的路线少于请求条数。");
        return new Result(DATASET, accepted.stream().map(Candidate::route).toList(), budget.visited, warnings);
    }

    record AlternativeSearch(List<StopPoint> stops, SearchOptions options, Candidate main, List<String> warnings, int visited) {
        Result primary() { return new Result(DATASET, List.of(main.route()), visited, warnings); }
    }

    private record StopPoint(String id, String name, Position requested) {}
    private record Candidate(Route route, Map<Integer, Double> distanceByEdge) {}

    private StopPoint resolve(Stop stop, SearchOptions options, int index, int total) {
        if (stop == null) throw RouteException.bad("停靠点不能为空");
        Set<Mode> modes = SearchOptions.modes(stop.modes(), false);
        if (!modes.isEmpty() && !modes.equals(Set.of(Mode.ROAD))) throw RouteException.bad("OSM 公路停靠点须允许公路方式");
        StopPoint result;
        if (stop.nodeId() != null && !stop.nodeId().isBlank()) {
            if (stop.lon() != null || stop.lat() != null) throw RouteException.bad("停靠点使用 nodeId 或经纬度其中一种");
            var place = places.get(stop.nodeId().strip());
            if (place == null) throw RouteException.bad("未知公路地点 ID: " + stop.nodeId());
            result = new StopPoint(place.id(), place.name(), place.position());
        } else {
            if (stop.lon() == null || stop.lat() == null || !Geo.valid(stop.lon(), stop.lat())) {
                throw RouteException.bad("停靠点须提供有效的经纬度或地点 ID");
            }
            result = new StopPoint(null, null, new Position(stop.lon(), stop.lat()));
        }
        if (!options.avoidance.allowsSnap(result.requested, result.requested, Mode.ROAD)) {
            throw RouteException.noRoute("SNAP_FAILED", stopLabel(result, index, total) + "位于公路硬规避区内。");
        }
        return result;
    }

    private Candidate route(List<StopPoint> stops, SearchOptions options, Map<Integer, Integer> used, Budget budget) {
        var weighting = new OsmRoadWeighting(road, rates, options, used, budget.deadline);
        var points = stops.stream().map(s -> new GHPoint(s.requested.lat(), s.requested.lon())).toList();
        var request = new GHRequest(points).setProfile(RoadGraph.PROFILE).setAlgorithm(Parameters.Algorithms.ASTAR_BI)
                .setPathDetails(List.of("leg_distance", "leg_time", "edge_id", "distance"));
        request.putHint(RoadGraph.REQUEST_WEIGHTING, weighting);
        request.putHint("instructions", false);
        request.putHint("lm.disable", !rates.landmarksEnabled() || !weighting.supportsLandmarks());
        request.putHint("way_point_max_distance", 0);
        request.putHint("max_visited_nodes", budget.remainingStates());
        request.putHint("timeout_ms", budget.remainingMillis());
        GHResponse response = road.hopper().route(request);
        if (response.hasErrors()) {
            if (budget.expired()) throw RouteException.timeout("公路");
            if (response.getErrors().stream().anyMatch(MaximumNodesExceededException.class::isInstance)) {
                throw RouteException.stateLimit("公路", budget.stateLimit);
            }
            for (Throwable error : response.getErrors()) {
                if (error instanceof PointNotFoundException pointError) {
                    int index = pointError.getPointIndex();
                    String label = stopLabel(stops.get(index), index, stops.size());
                    String reason = error instanceof PointOutOfBoundsException
                            ? "超出当前 OSM 公路数据的经纬度范围。"
                            : "附近未找到符合当前限制的公路。请把点选在可通行的道路附近，或检查规避区域和车辆限制。";
                    throw RouteException.noRoute("SNAP_FAILED", label + reason);
                }
            }
            throw RouteException.noRoute("NO_ROUTE", "当前停靠点或限制条件下，OSM 公路未找到可通行路线。");
        }
        budget.add(response.getHints().getInt("visited_nodes.sum", 0));
        ResponsePath path = response.getBest();
        if (path.hasErrors()) throw RouteException.noRoute("NO_ROUTE", "当前 OSM 公路条件下无法通行。");
        return result(stops, options, weighting, path);
    }

    private static String stopLabel(StopPoint stop, int index, int total) {
        String role = index == 0 ? "起点" : index == total - 1 ? "终点" : "途经点 " + index;
        Position point = stop.requested;
        String coordinates = String.format(Locale.ROOT, "%.5f, %.5f", point.lon(), point.lat());
        String name = stop.name == null ? "" : stop.name + " ";
        return role + "（" + name + coordinates + "）";
    }

    private Candidate result(List<StopPoint> requested, SearchOptions options, OsmRoadWeighting weighting, ResponsePath path) {
        var waypoints = path.getWaypoints();
        var stops = new ArrayList<SnappedStop>();
        double snapScore = 0;
        double radius = options.snapRadii.getOrDefault(Mode.ROAD, 5.0);
        for (int i = 0; i < requested.size(); i++) {
            var point = requested.get(i);
            var snapped = new Position(waypoints.getLon(i), waypoints.getLat(i));
            double distance = Geo.km(point.requested, snapped);
            if (distance > radius + 1e-8) {
                String reason = String.format(Locale.ROOT, "到可通行公路为 %.2f 公里，超过 %.2f 公里的吸附半径。", distance, radius);
                throw RouteException.noRoute("SNAP_FAILED", stopLabel(point, i, requested.size()) + reason);
            }
            if (!options.avoidance.allowsSnap(point.requested, snapped, Mode.ROAD)) {
                throw RouteException.noRoute("SNAP_FAILED", stopLabel(point, i, requested.size()) + "到吸附路段的连线穿过硬规避区。");
            }
            String id = point.id == null ? "road-stop-" + (i + 1) : point.id;
            String name = point.name == null ? "停靠点 " + (i + 1) : point.name;
            stops.add(new SnappedStop(i, id, name, Mode.ROAD, point.requested, snapped, distance));
            snapScore += distance * options.snapPenalty;
        }

        var details = path.getPathDetails();
        var legs = details.getOrDefault("leg_distance", List.of());
        var times = details.getOrDefault("leg_time", List.of());
        var edgeIds = details.getOrDefault("edge_id", List.of());
        var distances = details.getOrDefault("distance", List.of());
        var segments = new ArrayList<Segment>();
        var coverage = new LinkedHashMap<Integer, Double>();
        var geometry = path.getPoints();
        var base = road.hopper().getBaseGraph();
        Metrics total = Metrics.ZERO;
        double diversityCost = 0;
        int cursor = 0;
        for (int i = 0; i < legs.size(); i++) {
            PathDetail leg = legs.get(i);
            var legIds = new ArrayList<String>();
            var shape = new ArrayList<Position>();
            for (int j = leg.getFirst(); j <= leg.getLast(); j++) shape.add(new Position(geometry.getLon(j), geometry.getLat(j)));
            if (shape.size() == 1) shape.add(shape.getFirst());
            Metrics subtotal = Metrics.ZERO;
            var features = new ArrayList<RouteFeature>();
            double maxSlope = 0;
            while (cursor < edgeIds.size() && edgeIds.get(cursor).getFirst() < leg.getLast()) {
                int id = ((Number) edgeIds.get(cursor).getValue()).intValue();
                double km = ((Number) distances.get(cursor).getValue()).doubleValue() / 1000;
                var edge = base.getEdgeIteratorState(id, Integer.MIN_VALUE);
                subtotal = subtotal.plus(weighting.metrics(edge, km, 0));
                coverage.merge(id, km, (previous, current) -> Math.min(edge.getDistance() / 1000, previous + current));
                diversityCost += weighting.diversityPenalty(id, km);
                legIds.add("osm-" + id);
                var detail = edgeIds.get(cursor);
                var feature = weighting.feature(edge, Math.max(0, detail.getFirst() - leg.getFirst()),
                        Math.min(leg.getLast(), detail.getLast()) - leg.getFirst(), km);
                if (feature != null) RouteFeatures.add(features, feature);
                maxSlope = Math.max(maxSlope, weighting.maxSlope(edge));
                cursor++;
            }
            subtotal = new Metrics(((Number) leg.getValue()).doubleValue() / 1000,
                    ((Number) times.get(i).getValue()).doubleValue() / 60000,
                    subtotal.price(), subtotal.carbonKg(), subtotal.risk());
            var elevation = elevation(geometry, shape, leg.getFirst(), leg.getLast(), maxSlope);
            segments.add(new Segment(i + 1, Mode.ROAD, stops.get(i).nodeId(), stops.get(i + 1).nodeId(),
                    subtotal, legIds, shape, List.copyOf(features), elevation));
            total = total.plus(subtotal);
        }
        double score = Math.max(0, weighting.unscaledScore(path.getRouteWeight()) - diversityCost) + snapScore;
        return new Candidate(new Route(total, score, 0, stops, segments), coverage);
    }

    private static ElevationProfile elevation(PointList geometry, List<Position> shape, int first, int last,
                                              double maxSlope) {
        if (!geometry.is3D()) return null;
        List<ElevationSample> samples = new ArrayList<>();
        int stride = Math.max(1, (last - first + 510) / 511);
        double min = Double.POSITIVE_INFINITY, max = Double.NEGATIVE_INFINITY;
        double km = 0, ascent = 0, descent = 0, previous = 0;
        for (int i = first; i <= last; i++) {
            double meters = geometry.getEle(i);
            if (!Double.isFinite(meters)) return null;
            min = Math.min(min, meters);
            max = Math.max(max, meters);
            if (i > first) {
                km += Geo.km(shape.get(i - first - 1), shape.get(i - first));
                double delta = meters - previous;
                ascent += Math.max(0, delta);
                descent += Math.max(0, -delta);
            }
            if ((i - first) % stride == 0 || i == last) samples.add(new ElevationSample(km, meters));
            previous = meters;
        }
        return new ElevationProfile(ascent, descent, min, max, maxSlope, List.copyOf(samples));
    }

    private static double overlap(Candidate a, Candidate b) {
        double shared = 0;
        for (var entry : a.distanceByEdge.entrySet()) {
            shared += Math.min(entry.getValue(), b.distanceByEdge.getOrDefault(entry.getKey(), 0.0));
        }
        double aLength = a.distanceByEdge.values().stream().mapToDouble(Double::doubleValue).sum();
        double bLength = b.distanceByEdge.values().stream().mapToDouble(Double::doubleValue).sum();
        double length = Math.min(aLength, bLength);
        return length > 0 ? shared / length : 1;
    }

    private final class Budget {
        final long deadline;
        final int stateLimit;
        int visited;

        Budget(long deadline, int stateLimit) {
            this.deadline = deadline;
            this.stateLimit = stateLimit;
        }
        boolean expired() { return System.nanoTime() >= deadline; }
        int remainingStates() {
            if (expired()) throw RouteException.timeout("公路");
            if (visited >= stateLimit) throw RouteException.stateLimit("公路", stateLimit);
            return stateLimit - visited;
        }
        long remainingMillis() {
            if (expired()) throw RouteException.timeout("公路");
            return Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
        }
        void add(int states) {
            if (expired()) throw RouteException.timeout("公路");
            if (states > stateLimit - visited) throw RouteException.stateLimit("公路", stateLimit);
            visited += states;
        }
    }
}
