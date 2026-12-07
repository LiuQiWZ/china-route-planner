package cn.routeplanner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.locationtech.jts.geom.Envelope;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import static cn.routeplanner.RoutingModel.*;

@Service
final class WaterRoutePlanner {
    private static final double NEARBY_WATERWAY_KM = 0.2;
    private static final int SHORTCUT_LOOKAHEAD = 32;
    private static final Set<Mode> WATER_ONLY = Set.of(Mode.WATER);
    private static final double DEGREE_KM = Math.PI * Geo.EARTH_KM / 180;
    private final RoutePlanner network;
    private final NetworkGraph graph;
    private final WaterGeometry water;
    private final RouteConfig.Search settings;
    private final Semaphore permits;
    private final double minGrid, maxGrid, marginKm, speed, price, carbon, risk;

    WaterRoutePlanner(RoutePlanner network, NetworkGraph graph, WaterGeometry water, RouteConfig config) {
        this.network = network;
        this.graph = graph;
        this.water = water;
        settings = config.search();
        permits = new Semaphore(settings.concurrentSearches());
        var open = config.openWater();
        minGrid = SearchOptions.number(open == null ? null : open.minGridKm(), 0.025, 0.025, 2, "水面搜索最小网格");
        maxGrid = SearchOptions.number(open == null ? null : open.maxGridKm(), 2, minGrid, 10, "水面搜索最大网格");
        marginKm = SearchOptions.number(open == null ? null : open.searchMarginKm(), 80, 5, 800, "水面搜索边界");
        speed = SearchOptions.number(open == null ? null : open.speedKmh(), 25, 0.1, 150, "水面估算速度");
        price = SearchOptions.number(open == null ? null : open.pricePerKm(), .35, 0, 10000, "水面费用");
        carbon = SearchOptions.number(open == null ? null : open.carbonKgPerKm(), .085, 0, 10000, "水面碳排");
        risk = SearchOptions.number(open == null ? null : open.riskPerKm(), .015, 0, 10000, "水面风险");
    }

    boolean available() { return water.available(); }

    Result plan(Request request) {
        return plan(request, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs()), settings.maxVisitedStates());
    }

    Result plan(Request request, long deadline, int limit) {
        if (!available() || !WATER_ONLY.equals(request.modes())) return network.plan(request, deadline, limit);
        if (limit <= 0) throw RouteException.stateLimit("水路", limit);
        if (System.nanoTime() >= deadline) throw RouteException.timeout("水路");
        if (!permits.tryAcquire()) {
            throw new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_BUSY", "水面搜索请求过多，请稍后重试。");
        }
        try {
            var options = new SearchOptions(request, settings);
            if (Boolean.TRUE.equals(options.constraints.requireNavigableWater())) return network.plan(request, deadline, limit);

            boolean hasWaterways = graph.availableModes().contains(Mode.WATER);
            boolean hasCoordinates = request.stops() != null && request.stops().stream()
                    .anyMatch(stop -> stop != null && (stop.nodeId() == null || stop.nodeId().isBlank()));
            double radius = options.snapRadii.getOrDefault(Mode.WATER, 5.0);
            boolean retryWaterways = hasCoordinates && radius > NEARBY_WATERWAY_KM;
            int graphVisited = 0;
            if (hasWaterways) {
                var nearby = retryWaterways ? withSnapRadius(request, NEARBY_WATERWAY_KM) : request;
                // A coordinate query can still use the water surface if its
                // provisional search of nearby waterways runs out of time.
                long now = System.nanoTime();
                var budget = hasCoordinates
                        ? new RoutePlanner.Budget(now + Math.max(0, deadline - now) / 5, Math.max(1, limit / 5))
                        : new RoutePlanner.Budget(deadline, limit);
                try {
                    return network.plan(nearby, budget);
                } catch (RouteException failure) {
                    boolean limited = failure.code.equals("SEARCH_LIMIT");
                    if (!recoverable(failure) && !(hasCoordinates && limited)) throw failure;
                    retryWaterways |= limited;
                    graphVisited = budget.visited;
                }
            }
            var surface = new Search(request, options, deadline, limit - graphVisited);
            try {
                return addVisited(surface.calculate(), graphVisited);
            } catch (RouteException failure) {
                if (!recoverable(failure) || !hasWaterways || !retryWaterways) throw failure;
                int spent = graphVisited + surface.visited;
                try {
                    return addVisited(network.plan(request, deadline, limit - spent), spent);
                } catch (RouteException graphFailure) {
                    if (!recoverable(graphFailure)) throw graphFailure;
                    throw failure;
                }
            }
        } finally {
            permits.release();
        }
    }

    private static Result addVisited(Result result, int visited) {
        return visited == 0 ? result : new Result(result.dataset(), result.routes(), result.visitedStates() + visited, result.warnings());
    }

    private static Request withSnapRadius(Request request, double radius) {
        return new Request(request.stops(), request.modes(), request.objective(), request.weights(), request.constraints(),
                request.preferences(), request.avoidAreas(), Map.of(Mode.WATER, radius), request.snapCandidatesPerMode(),
                request.alternatives(), request.maxAlternativeOverlap(), request.legModes());
    }

    private static boolean recoverable(RouteException failure) {
        return failure.code.equals("SNAP_FAILED") || failure.code.equals("NO_ROUTE");
    }

    private record Input(String id, String name, Position point) {}
    private record Cell(int x, int y) {}
    private record Label(Cell cell, double score, double priority, double penalty, Label previous) {}
    private record Arrival(Label label, double score, double penalty) {}
    private record Leg(List<Position> points, double penalty) {}
    private record Endpoints(SnappedStop start, SnappedStop end) {}
    private record SolvedLeg(Endpoints endpoints, Leg path, WaterGeometry.Surface surface) {}

    private final class Search {
        final Request request;
        final SearchOptions options;
        final long deadline;
        final int limit;
        final double unitScore;
        int visited;
        boolean simplifyLimited;

        Search(Request request, SearchOptions options, long deadline, int limit) {
            this.request = request;
            this.options = options;
            this.deadline = deadline;
            this.limit = limit;
            unitScore = metrics(1).dot(options.weights) * options.modeMultipliers.getOrDefault(Mode.WATER, 1.0)
                    * options.classMultipliers.getOrDefault("open_water", 1.0);
        }

        Result calculate() {
            if (request.stops() == null || request.stops().size() < 2 || request.stops().size() > settings.maxStops()) {
                throw RouteException.bad("停靠点数量应在 2 到 " + settings.maxStops() + " 之间");
            }
            List<Input> inputs = new ArrayList<>();
            for (int i = 0; i < request.stops().size(); i++) inputs.add(input(request.stops().get(i), i));
            var paths = new ArrayList<SolvedLeg>();
            SnappedStop previous = null;
            for (int i = 1; i < inputs.size(); i++) {
                check();
                var solved = solveLeg(inputs.get(i - 1), inputs.get(i), i, previous);
                paths.add(solved);
                previous = solved.endpoints().end();
            }
            var stops = new ArrayList<SnappedStop>();
            var segments = new ArrayList<Segment>();
            Metrics total = Metrics.ZERO;
            double score = 0;
            for (int i = 1; i <= paths.size(); i++) {
                var solved = paths.get(i - 1);
                var start = solved.endpoints().start();
                var end = solved.endpoints().end();
                var leg = simplify(solved.path(), solved.surface());
                if (i == 1) {
                    stops.add(start);
                    score += start.snapKm() * options.snapPenalty;
                }
                double km = length(leg.points());
                var metrics = metrics(km);
                var features = List.of(new RouteFeature("WATER_AREA", "水面推算路径", 0, leg.points().size() - 1,
                        km, null, null, null));
                segments.add(new Segment(i, Mode.WATER, start.nodeId(), end.nodeId(), metrics,
                        List.of("water-area-leg-" + i), leg.points(), features, null));
                stops.add(end);
                total = total.plus(metrics);
                score += unitScore * km + leg.penalty() + end.snapKm() * options.snapPenalty;
            }
            var warnings = new ArrayList<String>();
            warnings.add("水面路径依据海岸、岛屿和内陆水面边界推算，用时与费用按配置估算。");
            warnings.add("水深、吃水和实时禁航信息尚未核实。可用规避区域排除已知禁航区。");
            if (simplifyLimited) warnings.add("水面路线简化达到时间上限，已保留验证通过的原始路径。");
            if (options.alternatives > 1) warnings.add("水面搜索返回一条已验证连通的路径。");
            return new Result("OSM", List.of(new Route(total, score, 0, stops, segments)), visited, warnings);
        }

        private SolvedLeg solveLeg(Input from, Input to, int leg, SnappedStop previous) {
            double snapRadius = options.snapRadii.getOrDefault(Mode.WATER, 5.0);
            double initialMargin = Math.max(snapRadius, Math.max(5, Geo.km(from.point(), to.point()) * .3));
            double previousMargin = 0;
            for (int expansion = 0; expansion <= 2; expansion++) {
                check();
                double margin = Math.min(800, Math.max(initialMargin * (1 << expansion), expansion == 2 ? marginKm : 0));
                if (margin == previousMargin) continue;
                previousMargin = margin;
                var bounds = bounds(from.point(), to.point(), margin);
                var surface = water.surface(bounds, this::check);
                var endpoints = snap(from, to, leg, surface, snapRadius, previous);
                if (endpoints == null) continue;
                validateConstraints(endpoints.start().snapped(), endpoints.end().snapped());
                var path = find(surface, endpoints.start().snapped(), endpoints.end().snapped(), bounds);
                if (path != null) return new SolvedLeg(endpoints, path, surface);
            }
            throw RouteException.noRoute("NO_ROUTE", "第 " + leg + " 程附近的水面不连通。请核对选点和水道覆盖。");
        }

        private Input input(Stop stop, int index) {
            if (stop == null) throw RouteException.bad("停靠点不能为空");
            var modes = SearchOptions.modes(stop.modes(), false);
            if (!modes.isEmpty() && !modes.equals(WATER_ONLY)) throw RouteException.bad("水路停靠点须允许水路方式");
            if (stop.nodeId() != null && !stop.nodeId().isBlank()) {
                if (stop.lon() != null || stop.lat() != null) throw RouteException.bad("停靠点使用 nodeId 或经纬度其中一种");
                var node = graph.node(stop.nodeId().strip());
                if (node == null || node.mode() != Mode.WATER) throw RouteException.bad("未知水路地点: " + stop.nodeId());
                return new Input(node.id(), node.name(), node.position());
            }
            if (stop.lon() == null || stop.lat() == null || !Geo.valid(stop.lon(), stop.lat())) {
                throw RouteException.bad("请提供有效的水路经纬度");
            }
            return new Input("water-stop-" + (index + 1), "水路选点 " + (index + 1), new Position(stop.lon(), stop.lat()));
        }

        private List<Position> snapCandidates(Input input, int index, WaterGeometry.Surface surface, double radius) {
            var candidates = surface.snapCandidates(input.point(), radius).stream()
                    .filter(p -> options.avoidance.allowsSnap(input.point(), p, Mode.WATER)).toList();
            if (candidates.isEmpty()) {
                throw RouteException.noRoute("SNAP_FAILED", "第 " + (index + 1) + " 个点附近未找到可接入的水面，请把点选在海面、河面或码头附近。");
            }
            return candidates;
        }

        private Endpoints snap(Input from, Input to, int leg, WaterGeometry.Surface surface, double radius, SnappedStop previous) {
            var starts = previous == null ? snapCandidates(from, leg - 1, surface, radius) : List.of(previous.snapped());
            var ends = snapCandidates(to, leg, surface, radius);
            Position bestStart = starts.getFirst(), bestEnd = ends.getFirst();
            double best = Double.POSITIVE_INFINITY;
            for (var start : starts) for (var end : ends) {
                check();
                double distance = Geo.km(from.point(), start) + Geo.km(to.point(), end);
                if (distance >= best) break;
                if (surface.connected(start, end)) {
                    bestStart = start;
                    bestEnd = end;
                    best = distance;
                    break;
                }
            }
            if (!Double.isFinite(best)) return null;
            return new Endpoints(previous == null ? snapped(from, leg - 1, bestStart) : previous, snapped(to, leg, bestEnd));
        }

        private SnappedStop snapped(Input input, int index, Position snapped) {
            return new SnappedStop(index, input.id(), input.name(), Mode.WATER, input.point(), snapped, Geo.km(input.point(), snapped));
        }

        private void validateConstraints(Position from, Position to) {
            var a = new NetworkGraph.Node(-1, "water-area-start", "", Mode.WATER, from);
            var b = new NetworkGraph.Node(-2, "water-area-end", "", Mode.WATER, to);
            var edge = new NetworkGraph.Edge(-1, "water-area", a, b, Mode.WATER, "open_water", "",
                    Set.of("WATER_AREA"), null, Metrics.ZERO, List.of(from, to),
                    new Envelope(Geo.coordinate(from), Geo.coordinate(to)));
            if (!options.allowsWaterSurface(edge)) {
                throw RouteException.noRoute("NO_ROUTE", "当前限制要求已知水路属性，水面推算路径缺少相应资料。可选择已标注航道或调整限制。");
            }
        }

        private Leg find(WaterGeometry.Surface surface, Position start, Position end, Envelope bounds) {
            double directCost = penalty(start, end);
            if (surface.covers(start, end) && directCost == 0 && acceptableRisk(start, end)) {
                return new Leg(List.of(start, end), 0);
            }
            double initial = Math.max(minGrid, Math.min(maxGrid, Geo.km(start, end) / 180));
            Leg coarse = grid(surface, start, end, bounds, initial, false);
            if (coarse != null || initial == minGrid) return coarse;
            // Refine beside shores and restricted areas while retaining large steps
            // in open water. Every candidate edge still needs full water coverage.
            Leg adaptive = grid(surface, start, end, bounds, initial, true);
            if (adaptive != null) return adaptive;
            for (double step = Math.max(minGrid, initial / 2); ; step = Math.max(minGrid, step / 2)) {
                Leg result = grid(surface, start, end, bounds, step, false);
                if (result != null || step == minGrid) return result;
                check();
            }
        }

        private Leg grid(WaterGeometry.Surface surface, Position start, Position end, Envelope bounds,
                         double coarseStep, boolean adaptive) {
            double step = adaptive ? minGrid : coarseStep;
            int maxStride = 1;
            while (adaptive && maxStride * 2 * step <= coarseStep) maxStride *= 2;
            double xScale = DEGREE_KM * Math.max(.1, Math.cos(Math.toRadians((start.lat() + end.lat()) / 2)));
            var queue = new PriorityQueue<Label>(Comparator.comparingDouble(Label::priority));
            var best = new HashMap<Cell, Double>();
            var wet = new HashMap<Cell, Boolean>();
            Cell first = new Cell(0, 0);
            queue.add(new Label(first, 0, Geo.km(start, end) * unitScore, 0, null));
            best.put(first, 0.0);
            Arrival arrival = null;
            while (!queue.isEmpty()) {
                if (arrival != null && (queue.peek().priority() >= arrival.score() || exhausted())) break;
                check();
                Label current = queue.remove();
                if (current.score() > best.getOrDefault(current.cell(), Double.POSITIVE_INFINITY)) continue;
                visited++;
                Position point = position(current.cell(), start, xScale, step);
                double remainingKm = Geo.km(point, end);
                if (remainingKm <= coarseStep * 3 && acceptableRisk(point, end)) {
                    double finishPenalty = penalty(point, end);
                    double score = current.score() + remainingKm * unitScore + finishPenalty;
                    if (Double.isFinite(score) && (arrival == null || score < arrival.score()) && surface.covers(point, end)) {
                        arrival = new Arrival(current, score, current.penalty() + finishPenalty);
                        if (finishPenalty == 0) break;
                    }
                }
                int stride = maxStride;
                while (stride > 1) {
                    double radius = stride * step * 1.5;
                    var neighborhood = new Envelope(point.lon() - radius / xScale, point.lon() + radius / xScale,
                            point.lat() - radius / DEGREE_KM, point.lat() + radius / DEGREE_KM);
                    if (penalty(neighborhood) == 0 && surface.covers(neighborhood)) break;
                    stride /= 2;
                }
                // Connect fine cells back to the shared coarse lattice when leaving
                // a shore. Otherwise fine searches would spread across the whole sea.
                int anchorX = Math.floorDiv(current.cell().x() + stride / 2, stride) * stride;
                int anchorY = Math.floorDiv(current.cell().y() + stride / 2, stride) * stride;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        Cell cell = new Cell(anchorX + dx * stride, anchorY + dy * stride);
                        if (cell.equals(current.cell())) continue;
                        Position next = position(cell, start, xScale, step);
                        if (!bounds.covers(Geo.coordinate(next)) || !Geo.valid(next.lon(), next.lat())) continue;
                        if (!wet.computeIfAbsent(cell, key -> surface.covers(next))) continue;
                        double km = Geo.km(point, next);
                        double score = current.score() + km * unitScore;
                        if (score >= best.getOrDefault(cell, Double.POSITIVE_INFINITY) || !acceptableRisk(point, next)) continue;
                        double penalty = penalty(point, next);
                        score += penalty;
                        if (!Double.isFinite(score) || score >= best.getOrDefault(cell, Double.POSITIVE_INFINITY)
                                || !surface.covers(point, next)) continue;
                        best.put(cell, score);
                        queue.add(new Label(cell, score, score + Geo.km(next, end) * unitScore,
                                current.penalty() + penalty, current));
                    }
                }
            }
            if (arrival == null) return null;
            var route = new ArrayList<Position>();
            route.add(end);
            for (Label at = arrival.label(); at != null; at = at.previous()) {
                var point = position(at.cell(), start, xScale, step);
                if (!point.equals(route.getLast())) route.add(point);
            }
            java.util.Collections.reverse(route);
            return new Leg(List.copyOf(route), arrival.penalty());
        }

        private Leg simplify(Leg leg, WaterGeometry.Surface surface) {
            var points = leg.points();
            if (points.size() < 3) return leg;
            var simplified = new ArrayList<Position>();
            int index = 0;
            double cost = 0;
            simplified.add(points.getFirst());
            while (index < points.size() - 1) {
                if (System.nanoTime() >= deadline) {
                    simplifyLimited = true;
                    return leg;
                }
                int farthest = index + 1;
                int window = Math.min(SHORTCUT_LOOKAHEAD, points.size() - 1 - index);
                for (int span = window; span > 1; span /= 2) {
                    int next = index + span;
                    if (System.nanoTime() >= deadline) {
                        simplifyLimited = true;
                        return leg;
                    }
                    if (acceptableRisk(points.get(index), points.get(next))
                            && penalty(points.get(index), points.get(next)) == 0
                            && surface.covers(points.get(index), points.get(next))) {
                        farthest = next;
                        break;
                    }
                }
                if (farthest == index + 1) cost += penalty(points.get(index), points.get(farthest));
                simplified.add(points.get(farthest));
                index = farthest;
            }
            return new Leg(List.copyOf(simplified), cost);
        }

        private boolean acceptableRisk(Position from, Position to) {
            return options.constraints.maxEdgeRisk() == null || Geo.km(from, to) * risk <= options.constraints.maxEdgeRisk();
        }

        private double penalty(Position from, Position to) {
            return options.avoidance.waterPenalty(new Envelope(Geo.coordinate(from), Geo.coordinate(to)),
                    () -> from.equals(to) ? Geo.FACTORY.createPoint(Geo.coordinate(from)) : Geo.line(List.of(from, to)));
        }

        private double penalty(Envelope bounds) {
            return options.avoidance.waterPenalty(bounds, () -> Geo.FACTORY.toGeometry(bounds));
        }

        private Metrics metrics(double km) {
            return new Metrics(km, km * 60 / speed * options.timeMultipliers.getOrDefault(Mode.WATER, 1.0),
                    km * price, km * carbon, km * risk);
        }

        private boolean exhausted() {
            return visited >= limit || System.nanoTime() >= deadline;
        }

        private void check() {
            if (visited >= limit) throw RouteException.stateLimit("水面", limit);
            if (System.nanoTime() >= deadline) throw RouteException.timeout("水面");
        }
    }

    private static double length(List<Position> points) {
        double km = 0;
        for (int i = 1; i < points.size(); i++) km += Geo.km(points.get(i - 1), points.get(i));
        return km;
    }

    private static Position position(Cell cell, Position start, double xScale, double step) {
        return new Position(start.lon() + cell.x() * step / xScale, start.lat() + cell.y() * step / DEGREE_KM);
    }

    private static Envelope bounds(Position a, Position b, double marginKm) {
        var envelope = new Envelope(Geo.coordinate(a), Geo.coordinate(b));
        double latitude = Math.max(Math.abs(a.lat()), Math.abs(b.lat()));
        envelope.expandBy(marginKm / DEGREE_KM / Math.max(.1, Math.cos(Math.toRadians(latitude))), marginKm / DEGREE_KM);
        return envelope;
    }
}
