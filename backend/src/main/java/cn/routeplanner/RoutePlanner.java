package cn.routeplanner;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import static cn.routeplanner.NetworkGraph.*;
import static cn.routeplanner.RoutingModel.*;

@Service
final class RoutePlanner {
    private final NetworkGraph graph;
    private final RouteConfig.Search settings;
    private final Semaphore permits;

    RoutePlanner(NetworkGraph graph, RouteConfig config) {
        this.graph = graph;
        settings = config.search();
        if (settings.maxStops() < 2 || settings.maxAreas() < 0 || settings.maxAreaVertices() < 0
                || settings.maxVisitedStates() < 1 || settings.timeoutMs() < 1 || settings.timeoutMs() > 600_000
                || settings.concurrentSearches() < 1) throw new IllegalArgumentException("route.search 限额配置无效");
        permits = new Semaphore(settings.concurrentSearches());
    }

    Result plan(Request request) {
        return plan(request, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs()),
                settings.maxVisitedStates());
    }

    Result plan(Request request, long deadline, int stateLimit) {
        return plan(request, new Budget(deadline, stateLimit));
    }

    Result plan(Request request, Budget budget) {
        budget.checkTime();
        if (budget.stateLimit <= 0) throw RouteException.stateLimit("路网", budget.stateLimit);
        if (!permits.tryAcquire()) {
            throw new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_BUSY", "搜索请求过多，请稍后重试。");
        }
        try {
            return calculate(request, budget);
        } finally {
            permits.release();
        }
    }

    private Result calculate(Request request, Budget budget) {
        if (graph.edgeCount == 0) {
            throw new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "NETWORK_EMPTY", "当前没有可用路网，请配置数据源。");
        }
        if (request == null || request.stops() == null || request.stops().size() < 2
                || request.stops().size() > settings.maxStops()) {
            throw RouteException.bad("停靠点数量应在 2 到 " + settings.maxStops() + " 之间");
        }
        var options = new SearchOptions(request, settings);
        if (!graph.availableModes().containsAll(options.modes)) {
            throw RouteException.noRoute("MODE_UNAVAILABLE", "所选交通方式包含尚未加载的路网。");
        }
        var stops = snap(request.stops(), options, budget);
        var heuristic = new Heuristic(stops, options.scoreFloor(graph));
        var costs = new HashMap<Integer, Double>();
        var penalized = new HashMap<Integer, Integer>();
        var results = new ArrayList<Solution>();
        var warnings = new ArrayList<String>();
        if (graph.dataset.equals("DEMO")) warnings.add("当前使用演示路网，距离、线路和费用均为示意。");

        Label first = search(stops, options, heuristic, budget, costs, penalized);
        if (first == null) throw RouteException.noRoute("NO_ROUTE", "当前交通方式、途经点或限制条件下未找到可通行路线。");
        Solution solution = reconstruct(first, options);
        results.add(solution);
        for (int attempt = 0; results.size() < options.alternatives && attempt < 3 * (options.alternatives - 1); attempt++) {
            for (Edge edge : solution.edges) {
                if (edge.mode() != Mode.TRANSFER) penalized.merge(edge.index(), 1, Integer::sum);
            }
            Label next;
            try {
                next = search(stops, options, heuristic, budget, costs, penalized);
            } catch (RouteException ex) {
                if (!ex.code.equals("SEARCH_LIMIT")) throw ex;
                warnings.add("备选路线搜索达到限额，已返回当前结果。");
                break;
            }
            if (next == null) break;
            solution = reconstruct(next, options);
            Solution candidate = solution;
            if (results.stream().allMatch(route -> diverse(route, candidate, options.maxOverlap))) results.add(solution);
        }
        if (results.size() < options.alternatives) warnings.add("符合重合度和搜索限制的路线少于请求条数。");
        var tags = results.stream().flatMap(candidate -> candidate.edges.stream())
                .flatMap(edge -> edge.tags().stream()).collect(java.util.stream.Collectors.toSet());
        if (tags.contains("DIRECT_AIR")) warnings.add("航空段为机场间直线，时间、费用和碳排按配置估算。");
        if (results.stream().flatMap(candidate -> candidate.edges.stream())
                .anyMatch(edge -> edge.mode() == Mode.RAIL && edge.id().startsWith("osm-rail-"))) {
            warnings.add("铁路按轨道连通性规划，时间、费用和碳排按配置估算。");
        }
        if (tags.contains("NAVIGABILITY_UNKNOWN")) warnings.add("部分水路只有河道几何，通航状态未知。");
        if (tags.contains("INFERRED_TRANSFER") || tags.contains("STATION_LINK")) warnings.add("部分站点接驳按邻近位置估算。");
        return new Result(graph.dataset, results.stream().map(Solution::route).toList(), budget.visited, warnings);
    }

    private record Snap(Node node, Position requested, double km) {}
    private record State(int node, int nextStop, int transfers, boolean usedLegMode) {}
    private record Label(State state, Node node, double score, double baseScore, double priority, long order,
                         Label previous, Edge edge, Snap snap) {}
    private record Solution(Route route, List<Edge> edges) {}

    private List<Map<Integer, Snap>> snap(List<Stop> requested, SearchOptions options, Budget budget) {
        var result = new ArrayList<Map<Integer, Snap>>();
        for (int i = 0; i < requested.size(); i++) {
            budget.checkTime();
            Stop stop = requested.get(i);
            if (stop == null) throw RouteException.bad("停靠点不能为空");
            var allowedModes = SearchOptions.modes(stop.modes(), false);
            if (allowedModes.isEmpty()) allowedModes = options.modes;
            if (!options.modes.containsAll(allowedModes)) throw RouteException.bad("停靠点的交通方式须包含在全局选择中");
            var candidates = new LinkedHashMap<Integer, Snap>();
            if (stop.nodeId() != null && !stop.nodeId().isBlank()) {
                if (stop.lon() != null || stop.lat() != null) throw RouteException.bad("停靠点使用 nodeId 或经纬度其中一种");
                Node node = graph.node(stop.nodeId().strip());
                if (node == null) throw RouteException.bad("未知节点 ID: " + stop.nodeId());
                if (!allowedModes.contains(node.mode())) throw RouteException.bad("节点交通方式不在停靠点允许范围内: " + node.id());
                if (options.avoidance.allowsSnap(node.position(), node.position(), node.mode())) {
                    candidates.put(node.index(), new Snap(node, node.position(), 0));
                }
            } else {
                if (stop.lon() == null || stop.lat() == null || !Geo.valid(stop.lon(), stop.lat())) {
                    throw RouteException.bad("停靠点须提供有效的经纬度或 nodeId");
                }
                var point = new Position(stop.lon(), stop.lat());
                for (Mode mode : allowedModes) {
                    for (Candidate candidate : graph.nearest(point, mode, options.snapRadii.getOrDefault(mode, 5.0),
                            options.snapCandidates, node -> {
                                budget.checkTime();
                                return options.avoidance.allowsSnap(point, node.position(), mode);
                            })) {
                        Node node = candidate.node();
                        candidates.put(node.index(), new Snap(node, point, candidate.km()));
                    }
                }
            }
            if (candidates.isEmpty()) throw RouteException.noRoute("SNAP_FAILED",
                    "第 " + (i + 1) + " 个停靠点无法接入所选路网。"
                        + (allowedModes.equals(Set.of(Mode.WATER))
                            ? "请选择码头或靠近已接入的航道和渡轮线。"
                            : "请检查吸附半径和硬规避区。"));
            result.add(candidates);
        }
        return result;
    }

    private Label search(List<Map<Integer, Snap>> stops, SearchOptions options, Heuristic heuristic,
                         Budget budget, Map<Integer, Double> costs, Map<Integer, Integer> penalized) {
        var queue = new PriorityQueue<Label>(Comparator.comparingDouble(Label::priority)
                .thenComparing(Comparator.comparingDouble(Label::score).reversed()).thenComparingLong(Label::order));
        var best = new HashMap<State, Label>();
        long order = 0;
        for (Snap start : stops.get(0).values()) {
            double score = start.km * options.snapPenalty;
            var state = new State(start.node.index(), 1, 0, false);
            push(queue, best, new Label(state, start.node, score, score,
                    score + heuristic.estimate(start.node, 1), order++, null, null, start));
        }
        while (!queue.isEmpty()) {
            budget.checkTime();
            Label label = queue.poll();
            if (best.get(label.state) != label) continue;
            budget.visit();
            int next = label.state.nextStop;
            if (next == stops.size()) return label;
            Snap snap = stops.get(next).get(label.node.index());
            if (snap != null && (options.legMode(next - 1) == null || label.state.usedLegMode)) {
                double penalty = snap.km * options.snapPenalty;
                var state = new State(label.node.index(), next + 1, label.state.transfers, false);
                double score = label.score + penalty;
                push(queue, best, new Label(state, label.node, score, label.baseScore + penalty,
                        score + heuristic.estimate(label.node, next + 1), order++, label, null, snap));
            }
            for (Edge edge : graph.outgoing(label.node)) {
                if (!options.allowsOnLeg(edge, next - 1)) continue;
                int transfers = label.state.transfers;
                if (edge.mode() == Mode.TRANSFER && options.limitedTransfers && ++transfers > options.maxTransfers) continue;
                double cost = costs.computeIfAbsent(edge.index(), key -> options.allows(edge)
                        ? options.score(edge) + options.avoidance.penalty(edge) : Avoidance.BLOCKED);
                if (!Double.isFinite(cost)) continue;
                double diversityPenalty = penalized.getOrDefault(edge.index(), 0) * (0.75 * cost + 0.01 * edge.metrics().km());
                var state = new State(edge.to().index(), next, transfers,
                        label.state.usedLegMode || edge.mode() == options.legMode(next - 1));
                double score = label.score + cost + diversityPenalty;
                var incumbent = best.get(state);
                if (incumbent != null && score >= incumbent.score) continue;
                push(queue, best, new Label(state, edge.to(), score, label.baseScore + cost,
                        score + heuristic.estimate(edge.to(), next), order++, label, edge, null));
            }
        }
        return null;
    }

    private static void push(PriorityQueue<Label> queue, Map<State, Label> best, Label label) {
        Label prior = best.get(label.state);
        if (prior == null || label.score < prior.score) {
            best.put(label.state, label);
            queue.add(label);
        }
    }

    private static final class Heuristic {
        private final List<Map<Integer, Snap>> stops;
        private final double floor;
        private final double[] tail;

        Heuristic(List<Map<Integer, Snap>> stops, double floor) {
            this.stops = stops;
            this.floor = floor;
            tail = new double[stops.size()];
            if (floor <= 0) return;
            for (int i = stops.size() - 2; i >= 1; i--) {
                double closest = Double.POSITIVE_INFINITY;
                for (Snap from : stops.get(i).values()) {
                    closest = Math.min(closest, closest(from.node, i + 1));
                }
                tail[i] = tail[i + 1] + closest;
            }
        }

        double estimate(Node from, int next) {
            return floor <= 0 || next == stops.size() ? 0 : floor * (closest(from, next) + tail[next]);
        }

        private double closest(Node from, int index) {
            double closest = Double.POSITIVE_INFINITY;
            for (Snap target : stops.get(index).values()) {
                closest = Math.min(closest, Geo.km(from.position(), target.node.position()));
            }
            return closest;
        }
    }

    private static Solution reconstruct(Label finish, SearchOptions options) {
        var chain = new ArrayList<Label>();
        for (Label label = finish; label != null; label = label.previous) chain.add(label);
        Collections.reverse(chain);
        var stops = new ArrayList<SnappedStop>();
        var segments = new ArrayList<Segment>();
        var edges = new ArrayList<Edge>();
        SegmentBuilder segment = null;
        Metrics totals = Metrics.ZERO;
        int transfers = 0;

        for (Label label : chain) {
            if (label.snap != null) {
                if (segment != null) segments.add(segment.finish());
                segment = null;
                var snap = label.snap;
                stops.add(new SnappedStop(stops.size(), snap.node.id(), snap.node.name(), snap.node.mode(),
                        snap.requested, snap.node.position(), snap.km));
                continue;
            }
            Edge edge = label.edge;
            if (edge.waterDock()) continue;
            if (segment == null || segment.mode != edge.mode()) {
                if (segment != null) segments.add(segment.finish());
                segment = new SegmentBuilder(stops.size(), edge.mode(), edge.from().id());
            }
            Metrics metrics = options.effectiveMetrics(edge);
            segment.add(edge, metrics);
            totals = totals.plus(metrics);
            edges.add(edge);
            if (edge.mode() == Mode.TRANSFER) transfers++;
        }
        return new Solution(new Route(totals, finish.baseScore, transfers, stops, segments), edges);
    }

    private static final class SegmentBuilder {
        final int leg;
        final Mode mode;
        final String from;
        final List<String> ids = new ArrayList<>();
        final List<Position> points = new ArrayList<>();
        final List<RouteFeature> features = new ArrayList<>();
        String to;
        Metrics total = Metrics.ZERO;

        SegmentBuilder(int leg, Mode mode, String from) {
            this.leg = leg;
            this.mode = mode;
            this.from = from;
        }

        void add(Edge edge, Metrics metrics) {
            int start = Math.max(0, points.size() - 1);
            points.addAll(edge.geometry().subList(points.isEmpty() ? 0 : 1, edge.geometry().size()));
            for (String kind : List.of("BRIDGE", "TUNNEL", "LOCK", "FERRY", "NAVIGABILITY_UNKNOWN")) {
                if (!edge.tags().contains(kind)) continue;
                var limits = edge.limits();
                RouteFeatures.add(features, new RouteFeature(kind, "", start, points.size() - 1, metrics.km(),
                        limits == null ? null : limits.heightM(), limits == null ? null : limits.weightT(),
                        limits == null ? null : limits.draftM()));
            }
            ids.add(edge.id());
            to = edge.to().id();
            total = total.plus(metrics);
        }

        Segment finish() { return new Segment(leg, mode, from, to, total, ids, points, List.copyOf(features), null); }
    }

    private static boolean diverse(Solution first, Solution second, double threshold) {
        if (first.edges.equals(second.edges)) return false;
        Map<String, Double> a = physicalEdges(first.edges);
        Map<String, Double> b = physicalEdges(second.edges);
        double length = Math.min(a.values().stream().mapToDouble(Double::doubleValue).sum(),
                b.values().stream().mapToDouble(Double::doubleValue).sum());
        if (length <= 0) return false;
        double common = a.entrySet().stream().filter(e -> b.containsKey(e.getKey())).mapToDouble(Map.Entry::getValue).sum();
        return common / length <= threshold;
    }

    private static Map<String, Double> physicalEdges(List<Edge> edges) {
        var result = new HashMap<String, Double>();
        for (Edge edge : edges) {
            if (edge.mode() != Mode.TRANSFER) result.put(edge.id().replaceFirst("~reverse$", ""), edge.metrics().km());
        }
        return result;
    }

    static final class Budget {
        final long deadline;
        final int stateLimit;
        int visited;

        Budget(long deadline, int stateLimit) {
            this.deadline = deadline;
            this.stateLimit = stateLimit;
        }
        void checkTime() {
            if (System.nanoTime() >= deadline) throw RouteException.timeout("路网");
        }
        void visit() {
            if (visited >= stateLimit) throw RouteException.stateLimit("路网", stateLimit);
            visited++;
        }
    }
}
