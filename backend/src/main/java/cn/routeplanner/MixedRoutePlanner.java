package cn.routeplanner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.locationtech.jts.geom.Envelope;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import static cn.routeplanner.RoutingModel.*;

@Service
final class MixedRoutePlanner {
    private static final Set<String> ROAD_TAGS = Set.of("TOLL", "HIGHWAY", "FERRY", "UNPAVED",
            "HAZMAT_RESTRICTED", "BRIDGE", "TUNNEL");
    private final NetworkGraph graph;
    private final RoadPlaces places;
    private final RoutePlanner network;
    private final WaterRoutePlanner water;
    private final OsmRoadPlanner road;
    private final RouteConfig.Search settings;
    private final Semaphore permits;
    private final double connectorKm, transferMinutes;
    private final int stationCount;

    MixedRoutePlanner(NetworkGraph graph, RoadPlaces places, RoutePlanner network, OsmRoadPlanner road,
                      WaterRoutePlanner water, RouteConfig config) {
        this.graph = graph;
        this.places = places;
        this.network = network;
        this.water = water;
        this.road = road;
        settings = config.search();
        permits = new Semaphore(settings.concurrentSearches());
        connectorKm = SearchOptions.number(settings.maxRoadConnectorKm(), 3, 0, 15, "接驳最大距道路");
        transferMinutes = SearchOptions.number(settings.transferMinutes(), 8, 0.01, 120, "接驳基础用时");
        stationCount = SearchOptions.integer(settings.mixedStationCandidates(), 2, 1, 4, "联运候选站数");
    }

    Result plan(Request request) {
        if (!permits.tryAcquire()) {
            throw new RouteException(HttpStatus.SERVICE_UNAVAILABLE, "SEARCH_BUSY", "联运搜索请求过多，请稍后重试。");
        }
        try {
            return new Search(request).calculate();
        } finally {
            permits.release();
        }
    }

    private record Leg(Route route, List<String> warnings) {}

    private final class Search {
        final Request request;
        final SearchOptions options;
        final Set<Mode> transitModes;
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs());
        final Map<Request, Result> cached = new HashMap<>();
        int visited;
        boolean limited;

        Search(Request request) {
            this.request = request;
            options = new SearchOptions(request, settings);
            transitModes = EnumSet.copyOf(options.modes);
            transitModes.remove(Mode.ROAD);
            if (!graph.availableModes().containsAll(transitModes)) {
                throw RouteException.noRoute("MODE_UNAVAILABLE", "所选交通方式包含尚未加载的路网。");
            }
        }

        Result calculate() {
            if (request.stops() == null || request.stops().size() < 2 || request.stops().size() > settings.maxStops()) {
                throw RouteException.bad("停靠点数量应在 2 到 " + settings.maxStops() + " 之间");
            }
            var stops = request.stops().stream().map(this::normalize).toList();
            List<Leg> complete = List.of(new Leg(new Route(Metrics.ZERO, 0, 0, List.of(), List.of()), List.of()));
            for (int i = 1; i < stops.size(); i++) {
                List<Leg> next = candidates(stops.get(i - 1), stops.get(i), options.legMode(i - 1));
                var merged = new ArrayList<Leg>();
                for (Leg prefix : complete) {
                    for (Leg suffix : next) {
                        if (prefix.route.transfers() + suffix.route.transfers() <= options.maxTransfers
                                && joins(prefix.route, suffix.route)) merged.add(join(prefix, suffix, i));
                    }
                }
                if (merged.isEmpty()) {
                    if (limited) throw RouteException.limit();
                    throw RouteException.noRoute("NO_ROUTE", "第 " + i + " 程未找到符合当前限制的可达路线。");
                }
                merged.sort(Comparator.comparingDouble(item -> item.route.score()));
                Map<String, Integer> perAnchor = new HashMap<>();
                complete = merged.stream().filter(item -> {
                    var last = item.route.stops().getLast();
                    String key = last.mode() + "|" + last.nodeId() + "|" + item.route.transfers();
                    return perAnchor.merge(key, 1, Integer::sum) <= options.alternatives;
                }).toList();
            }
            var selected = select(complete);
            var warnings = new LinkedHashSet<String>();
            selected.forEach(item -> warnings.addAll(item.warnings));
            if (limited) warnings.add("联运候选搜索达到限额，已返回找到的路线。");
            if (selected.size() < options.alternatives) warnings.add("满足限制与重合度的备选路线少于请求条数。");
            return new Result("OSM", selected.stream().map(Leg::route).toList(), visited, List.copyOf(warnings));
        }

        private List<Leg> select(List<Leg> ranked) {
            var selected = new ArrayList<Leg>();
            for (Leg candidate : ranked) {
                if (selected.stream().noneMatch(existing -> existing.route.segments().equals(candidate.route.segments())
                        || overlap(existing.route, candidate.route) > options.maxOverlap)) {
                    selected.add(candidate);
                }
                if (selected.size() == options.alternatives) break;
            }
            return selected;
        }

        private Stop normalize(Stop stop) {
            if (stop == null) throw RouteException.bad("停靠点不能为空");
            Set<Mode> allowed = SearchOptions.modes(stop.modes(), false);
            if (allowed.isEmpty()) allowed = options.modes;
            if (!options.modes.containsAll(allowed)) throw RouteException.bad("停靠点方式须包含在全局选择中。");
            if (stop.nodeId() == null || stop.nodeId().isBlank()) {
                if (stop.lon() == null || stop.lat() == null || !Geo.valid(stop.lon(), stop.lat())) {
                    throw RouteException.bad("停靠点须提供有效经纬度或地点 ID。");
                }
                return new Stop(null, stop.lon(), stop.lat(), allowed);
            }
            if (stop.lon() != null || stop.lat() != null) throw RouteException.bad("停靠点使用 nodeId 或经纬度其中一种");
            var id = stop.nodeId().strip();
            if (places.get(id) != null && allowed.contains(Mode.ROAD)) return new Stop(id, null, null, Set.of(Mode.ROAD));
            var node = graph.node(id);
            if (node == null || !allowed.contains(node.mode()) || node.mode() == Mode.ROAD) {
                throw RouteException.bad("停靠点不存在或方式不匹配: " + id);
            }
            return new Stop(id, null, null, Set.of(node.mode()));
        }

        private List<Leg> candidates(Stop from, Stop to, Mode selected) {
            if (selected == Mode.ROAD) return roadOnly(from, to);
            var candidates = new ArrayList<Leg>();
            boolean fromRoad = from.modes().contains(Mode.ROAD);
            boolean toRoad = to.modes().contains(Mode.ROAD);
            OsmRoadPlanner.AlternativeSearch roadAlternatives = null;
            if (selected == null && fromRoad && toRoad) {
                if (request.stops().size() == 2 && options.alternatives > 1) {
                    roadAlternatives = startRoadAlternatives(from, to);
                    if (roadAlternatives != null) append(candidates, roadAlternatives.primary());
                } else {
                    append(candidates, solve(onlyRoad(from), onlyRoad(to), Set.of(Mode.ROAD), options.alternatives));
                }
            }
            Stop transitStart = withoutRoad(from), transitEnd = withoutRoad(to);
            if (transitStart != null && transitEnd != null
                    && (selected == null || transitStart.modes().contains(selected) && transitEnd.modes().contains(selected))) {
                append(candidates, solve(selected == null ? transitStart : inMode(transitStart, selected),
                        selected == null ? transitEnd : inMode(transitEnd, selected),
                        selected == null ? transitModes : Set.of(selected), options.alternatives));
            }
            if (options.maxTransfers == 0) return finishRoadAlternatives(candidates, roadAlternatives);
            if (selected == null && !fromRoad && !toRoad && options.maxTransfers >= 2
                    && java.util.Collections.disjoint(from.modes(), to.modes())) {
                for (SnappedStop start : transferStations(from)) {
                    for (SnappedStop end : transferStations(to)) {
                        var byRoad = roadBetween(start, end);
                        if (byRoad != null) candidates.add(byRoad);
                    }
                }
            }
            // Try a single rail, water or air service with one road access leg at either end as needed.
            for (Mode mode : transitModes) {
                if (selected != null && selected != mode) continue;
                if (fromRoad && transitEnd != null && transitEnd.modes().contains(mode)) {
                    assisted(candidates, from, transitEnd, mode, true, false);
                }
                if (toRoad && transitStart != null && transitStart.modes().contains(mode)) {
                    assisted(candidates, transitStart, to, mode, false, true);
                }
                if (fromRoad && toRoad && options.maxTransfers >= 2) {
                    assisted(candidates, from, to, mode, true, true);
                }
            }
            return finishRoadAlternatives(candidates, roadAlternatives);
        }

        private OsmRoadPlanner.AlternativeSearch startRoadAlternatives(Stop from, Stop to) {
            if (!roadConstraintsSupported()) return null;
            try {
                var sub = subRequest(onlyRoad(from), onlyRoad(to), Set.of(Mode.ROAD), options.alternatives);
                var search = road.startAlternatives(sub, deadline, settings.maxVisitedStates() - visited);
                visited += search.visited();
                return search;
            } catch (RouteException error) {
                if (error.code.equals("SEARCH_LIMIT")) limited = true;
                else if (error.status != HttpStatus.UNPROCESSABLE_CONTENT) throw error;
                return null;
            }
        }

        private List<Leg> finishRoadAlternatives(List<Leg> choices, OsmRoadPlanner.AlternativeSearch search) {
            if (search == null) return choices;
            double roadScore = choices.getFirst().route.score();
            var better = choices.stream().filter(candidate -> candidate.route.score() < roadScore)
                    .sorted(Comparator.comparingDouble(candidate -> candidate.route.score())).toList();
            // Every road alternative has the same snaps and a base score at
            // least that of the primary road route.
            if (select(better).size() == options.alternatives) return choices;
            try {
                var result = road.finishAlternatives(search, deadline, settings.maxVisitedStates() - visited);
                visited += result.visitedStates();
                choices.removeFirst();
                choices.addAll(0, result.routes().stream().map(route -> new Leg(route, result.warnings())).toList());
            } catch (RouteException error) {
                if (!error.code.equals("SEARCH_LIMIT")) throw error;
                limited = true;
            }
            return choices;
        }

        private List<Leg> roadOnly(Stop from, Stop to) {
            var choices = new ArrayList<Leg>();
            boolean fromRoad = from.modes().contains(Mode.ROAD), toRoad = to.modes().contains(Mode.ROAD);
            if (fromRoad && toRoad) {
                append(choices, solve(onlyRoad(from), onlyRoad(to), Set.of(Mode.ROAD), options.alternatives));
            } else if (options.maxTransfers > 0 && fromRoad) {
                for (var station : transferStations(to)) addRoadAccess(choices, from, station, true);
            } else if (options.maxTransfers > 0 && toRoad) {
                for (var station : transferStations(from)) addRoadAccess(choices, to, station, false);
            } else if (options.maxTransfers >= 2) {
                for (var start : transferStations(from)) for (var end : transferStations(to)) {
                    var leg = roadBetween(start, end);
                    if (leg != null) choices.add(leg);
                }
            }
            return choices;
        }

        private void addRoadAccess(List<Leg> choices, Stop user, SnappedStop station, boolean roadFirst) {
            var leg = roadAccess(user, station, roadFirst);
            if (leg == null) return;
            var route = leg.route;
            choices.add(new Leg(new Route(route.metrics(), route.score() + station.snapKm() * options.snapPenalty,
                    route.transfers(), route.stops(), route.segments()), leg.warnings));
        }

        private void assisted(List<Leg> choices, Stop from, Stop to, Mode mode, boolean access, boolean egress) {
            var starts = access ? stations(from, mode) : List.of(inMode(from, mode));
            var ends = egress ? stations(to, mode) : List.of(inMode(to, mode));
            for (Stop start : starts) {
                for (Stop end : ends) {
                    if (start.equals(end)) continue;
                    var transit = solve(start, end, Set.of(mode), 1);
                    if (transit == null || transit.routes().getFirst().segments().isEmpty()) continue;
                    var route = transit.routes().getFirst();
                    var before = access ? roadAccess(from, route.stops().getFirst(), true) : null;
                    if (access && before == null) continue;
                    var after = egress ? roadAccess(to, route.stops().getLast(), false) : null;
                    if (egress && after == null) continue;
                    var leg = new Leg(route, transit.warnings());
                    if (access) leg = combine(before, leg, before.route.stops().getFirst(), leg.route.stops().getLast());
                    if (egress) leg = combine(leg, after, leg.route.stops().getFirst(), after.route.stops().getLast());
                    choices.add(leg);
                }
            }
        }

        private List<Stop> stations(Stop endpoint, Mode mode) {
            Position center = endpoint.nodeId() == null ? new Position(endpoint.lon(), endpoint.lat())
                    : places.get(endpoint.nodeId()).position();
            double radius = options.snapRadii.getOrDefault(mode, 5.0);
            return graph.nearest(center, mode, radius, stationCount, node -> !node.name().isBlank()).stream()
                    .map(candidate -> new Stop(candidate.node().id(), null, null, Set.of(mode))).toList();
        }

        private List<SnappedStop> transferStations(Stop stop) {
            if (stop.nodeId() != null) {
                var node = graph.node(stop.nodeId());
                return options.avoidance.allowsSnap(node.position(), node.position(), node.mode())
                        ? List.of(new SnappedStop(0, node.id(), node.name(), node.mode(), node.position(), node.position(), 0))
                        : List.of();
            }
            var point = new Position(stop.lon(), stop.lat());
            return stop.modes().stream().flatMap(mode -> graph.nearest(point, mode,
                    options.snapRadii.getOrDefault(mode, 5.0), stationCount,
                    node -> !node.name().isBlank() && options.avoidance.allowsSnap(point, node.position(), mode)).stream())
                    .map(candidate -> {
                        var node = candidate.node();
                        return new SnappedStop(0, node.id(), node.name(), node.mode(), point, node.position(), candidate.km());
                    }).toList();
        }

        private Leg roadBetween(SnappedStop start, SnappedStop end) {
            var planned = solve(roadPoint(start.snapped()), roadPoint(end.snapped()), Set.of(Mode.ROAD), 1);
            if (planned == null) return null;
            var route = planned.routes().getFirst();
            var access = transfer(route.stops().getFirst(), start, false);
            var egress = transfer(route.stops().getLast(), end, true);
            if (access == null || egress == null) return null;
            double snap = (start.snapKm() + end.snapKm()) * options.snapPenalty;
            var roadLeg = new Leg(new Route(route.metrics(), route.score() + snap, 0, route.stops(), route.segments()),
                    planned.warnings());
            return combine(combine(access, roadLeg, start, route.stops().getLast()), egress, start, end);
        }

        private Leg roadAccess(Stop user, SnappedStop station, boolean roadFirst) {
            var point = roadPoint(station.snapped());
            Stop origin = onlyRoad(user);
            var result = solve(roadFirst ? origin : point, roadFirst ? point : origin, Set.of(Mode.ROAD), 1);
            if (result == null) return null;
            var route = result.routes().getFirst();
            SnappedStop roadSide = roadFirst ? route.stops().getLast() : route.stops().getFirst();
            var direct = transfer(roadSide, station, roadFirst);
            if (direct == null) return null;
            var segments = new ArrayList<>(route.segments());
            segments.add(roadFirst ? segments.size() : 0, direct.route.segments().getFirst());
            var warnings = union(result.warnings(), direct.warnings);
            return new Leg(new Route(route.metrics().plus(direct.route.metrics()), route.score() + direct.route.score(),
                    1, roadFirst ? List.of(route.stops().getFirst(), station) : List.of(station, route.stops().getLast()), segments), warnings);
        }

        private Leg transfer(SnappedStop roadSide, SnappedStop station, boolean roadFirst) {
            double km = Geo.km(roadSide.snapped(), station.snapped());
            if (km > connectorKm || Geo.crossesAntimeridian(roadSide.snapped(), station.snapped())) return null;
            var a = new NetworkGraph.Node(-1, roadSide.nodeId(), roadSide.name(), Mode.ROAD, roadSide.snapped());
            var b = new NetworkGraph.Node(-1, station.nodeId(), station.name(), station.mode(), station.snapped());
            var from = roadFirst ? a : b;
            var to = roadFirst ? b : a;
            var id = "road-access-" + b.id();
            var points = List.of(from.position(), to.position());
            var edge = new NetworkGraph.Edge(-1, id, from, to, Mode.TRANSFER, "station_access", "",
                    Set.of("INFERRED_TRANSFER"), null, new Metrics(km, transferMinutes + km * 12, 0, 0, 0), points,
                    new Envelope(Geo.coordinate(from.position()), Geo.coordinate(to.position())));
            if (!options.allows(edge)) return null;
            double area = options.avoidance.penalty(edge);
            if (!Double.isFinite(area)) return null;
            var metrics = options.effectiveMetrics(edge);
            var segment = new Segment(1, Mode.TRANSFER, from.id(), to.id(), metrics, List.of(id), points);
            var route = new Route(metrics, options.score(edge) + area, 1, List.of(), List.of(segment));
            return new Leg(route, List.of("公路与站点间的接驳位置和用时按邻近道路估算。"));
        }

        private Result solve(Stop from, Stop to, Set<Mode> modes, int alternatives) {
            boolean onRoad = modes.equals(Set.of(Mode.ROAD));
            if (onRoad && !roadConstraintsSupported()) return null;
            var sub = subRequest(from, to, modes, alternatives);
            if (cached.containsKey(sub)) return cached.get(sub);
            try {
                var result = onRoad ? road.plan(sub, deadline, settings.maxVisitedStates() - visited)
                        : modes.equals(Set.of(Mode.WATER))
                            ? water.plan(sub, deadline, settings.maxVisitedStates() - visited)
                            : network.plan(sub, deadline, settings.maxVisitedStates() - visited);
                visited += result.visitedStates();
                cached.put(sub, result);
                return result;
            } catch (RouteException error) {
                if (error.code.equals("SEARCH_LIMIT")) limited = true;
                else if (error.status != HttpStatus.UNPROCESSABLE_CONTENT) throw error;
                cached.put(sub, null);
                return null;
            }
        }

        private boolean roadConstraintsSupported() {
            return !Boolean.TRUE.equals(options.constraints.requireAccessible())
                    && !Boolean.TRUE.equals(options.constraints.hazardousCargo())
                    && options.constraints.emissionClass() == null;
        }

        private Request subRequest(Stop from, Stop to, Set<Mode> modes, int alternatives) {
            boolean onRoad = modes.equals(Set.of(Mode.ROAD));
            return new Request(List.of(from, to), modes, request.objective(), request.weights(),
                    onRoad ? roadConstraints(options.constraints) : request.constraints(),
                    onRoad ? roadPreferences(request.preferences()) : request.preferences(),
                    request.avoidAreas(), request.snapRadiusKm(), onRoad ? Integer.valueOf(1) : request.snapCandidatesPerMode(),
                    alternatives, request.maxAlternativeOverlap());
        }
    }

    private static Constraints roadConstraints(Constraints c) {
        return new Constraints(c.avoidTolls(), c.avoidHighways(), c.avoidFerries(), c.avoidUnpaved(), c.requireAccessible(),
                c.hazardousCargo(), c.traveler(), c.heightM(), c.widthM(), c.lengthM(), c.weightT(), c.axleT(),
                null, c.emissionClass(), c.maxEdgeRisk(), null, c.excludedEdgeIds(), roadClasses(c.excludedClasses()), null,
                roadTags(c.excludedTags()), roadTags(c.requiredTags()), c.avoidBridges(), c.avoidTunnels(),
                c.maxSlopePercent(), c.requireKnownLimits(), null);
    }

    private static Preferences roadPreferences(Preferences preferences) {
        if (preferences == null || preferences.classMultipliers() == null) return preferences;
        Set<String> classes = roadClasses(preferences.classMultipliers().keySet());
        var factors = new HashMap<String, Double>();
        for (String key : classes) factors.put(key, preferences.classMultipliers().get(key));
        return new Preferences(preferences.modeMultipliers(), factors, preferences.timeMultipliers(),
                preferences.transferPenalty(), preferences.snapPenaltyPerKm(), preferences.ascentPenaltyPer100M());
    }

    private static Set<String> roadClasses(Set<String> classes) {
        if (classes == null) return null;
        return classes.stream().filter(name -> {
            String key = name.strip();
            return key.equalsIgnoreCase("expressway") || java.util.Arrays.stream(com.graphhopper.routing.ev.RoadClass.values())
                    .anyMatch(roadClass -> roadClass.name().equalsIgnoreCase(key));
        }).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static Set<String> roadTags(Set<String> tags) {
        if (tags == null) return null;
        return tags.stream().map(tag -> tag.toUpperCase(java.util.Locale.ROOT)).filter(ROAD_TAGS::contains)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static Stop onlyRoad(Stop stop) { return inMode(stop, Mode.ROAD); }

    private static Stop roadPoint(Position position) {
        return new Stop(null, position.lon(), position.lat(), Set.of(Mode.ROAD));
    }
    private static Stop inMode(Stop stop, Mode mode) { return new Stop(stop.nodeId(), stop.lon(), stop.lat(), Set.of(mode)); }

    private static Stop withoutRoad(Stop stop) {
        var modes = EnumSet.copyOf(stop.modes());
        modes.remove(Mode.ROAD);
        return modes.isEmpty() ? null : new Stop(stop.nodeId(), stop.lon(), stop.lat(), modes);
    }

    private static void append(List<Leg> list, Result result) {
        if (result != null) for (Route route : result.routes()) list.add(new Leg(route, result.warnings()));
    }

    private static boolean joins(Route prefix, Route suffix) {
        if (prefix.stops().isEmpty()) return true;
        var a = prefix.stops().getLast();
        var b = suffix.stops().getFirst();
        return a.mode() == b.mode() && (a.mode() == Mode.ROAD || a.nodeId().equals(b.nodeId()));
    }

    private static List<String> union(List<String> left, List<String> right) {
        var items = new LinkedHashSet<>(left);
        items.addAll(right);
        return List.copyOf(items);
    }

    private static Leg combine(Leg left, Leg right, SnappedStop start, SnappedStop end) {
        var a = left.route;
        var b = right.route;
        var segments = new ArrayList<>(a.segments());
        segments.addAll(b.segments());
        return new Leg(new Route(a.metrics().plus(b.metrics()), a.score() + b.score(), a.transfers() + b.transfers(),
                List.of(start, end), segments), union(left.warnings, right.warnings));
    }

    private static Leg join(Leg prefix, Leg suffix, int leg) {
        var a = prefix.route;
        var b = suffix.route;
        var stops = new ArrayList<>(a.stops());
        if (stops.isEmpty()) stops.add(withIndex(b.stops().getFirst(), 0));
        stops.add(withIndex(b.stops().getLast(), leg));
        var segments = new ArrayList<>(a.segments());
        for (var s : b.segments()) {
            segments.add(new Segment(leg, s.mode(), s.from(), s.to(), s.metrics(), s.edgeIds(), s.geometry(), s.features(), s.elevation()));
        }
        return new Leg(new Route(a.metrics().plus(b.metrics()), a.score() + b.score(), a.transfers() + b.transfers(), stops, segments),
                union(prefix.warnings, suffix.warnings));
    }

    private static SnappedStop withIndex(SnappedStop stop, int index) {
        return new SnappedStop(index, stop.nodeId(), stop.name(), stop.mode(), stop.requested(), stop.snapped(), stop.snapKm());
    }

    private static double overlap(Route a, Route b) {
        var ids = physicalEdges(a);
        var other = physicalEdges(b);
        int count = Math.min(ids.size(), other.size());
        if (count == 0) return 1;
        return (double) ids.stream().filter(other::contains).count() / count;
    }

    private static Set<String> physicalEdges(Route route) {
        var ids = new java.util.HashSet<String>();
        for (var segment : route.segments()) {
            if (segment.mode() == Mode.TRANSFER) continue;
            for (String id : segment.edgeIds()) ids.add(id.endsWith("~reverse") ? id.substring(0, id.length() - 8) : id);
        }
        return ids;
    }
}
