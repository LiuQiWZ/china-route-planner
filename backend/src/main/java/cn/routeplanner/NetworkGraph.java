package cn.routeplanner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Set;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Predicate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.strtree.STRtree;

import static cn.routeplanner.RoutingModel.*;

final class NetworkGraph {
    record Node(int index, String id, String name, Mode mode, Position position) {}
    record Limits(Double heightM, Double widthM, Double lengthM, Double weightT, Double axleT,
                  Double draftM, Integer minEmissionClass, Boolean hazardousAllowed, Boolean accessible,
                  Set<Traveler> travelers) {}

    record Edge(int index, String id, Node from, Node to, Mode mode, String edgeClass, String operator,
                Set<String> tags, Limits limits, Metrics metrics, List<Position> geometry,
                Envelope envelope) {
        boolean waterDock() {
            return mode == Mode.WATER && (tags.contains("WATER_DOCK") || tags.contains("STATION_LINK"));
        }
    }

    record Candidate(Node node, double km) {}

    final String dataset;
    final int nodeCount;
    final int edgeCount;
    final Map<Mode, Integer> edgeCounts;
    final Map<Mode, Metrics> metricFloors;
    private final Map<String, Node> nodesById;
    private final List<Node> named;
    private final List<List<Edge>> outgoing;
    private final Map<Mode, STRtree> indexes;

    NetworkGraph(String dataset, Map<String, Node> nodes, List<Edge> edges) {
        this.dataset = dataset;
        nodesById = Map.copyOf(nodes);
        nodeCount = nodes.size();
        edgeCount = edges.size();
        var counts = new EnumMap<Mode, Integer>(Mode.class);
        var floors = new EnumMap<Mode, Metrics>(Mode.class);
        var adjacency = new ArrayList<List<Edge>>(nodeCount);
        for (int i = 0; i < nodeCount; i++) adjacency.add(null);
        indexes = new EnumMap<>(Mode.class);
        var connected = new boolean[nodeCount];

        for (Edge edge : edges) {
            int from = edge.from.index;
            if (adjacency.get(from) == null) adjacency.set(from, new ArrayList<>());
            adjacency.get(from).add(edge);
            connected[from] = true;
            connected[edge.to.index] = true;
            counts.merge(edge.mode, 1, Integer::sum);
            double km = Geo.km(edge.from.position, edge.to.position);
            if (km > 0) floors.merge(edge.mode, edge.metrics.scale(1 / km), NetworkGraph::minMetrics);
        }
        adjacency.replaceAll(list -> list == null ? List.of() : List.copyOf(list));
        outgoing = List.copyOf(adjacency);
        edgeCounts = Map.copyOf(counts);
        metricFloors = Map.copyOf(floors);
        for (Node node : nodes.values()) {
            if (!connected[node.index]) continue;
            var coord = Geo.coordinate(node.position);
            indexes.computeIfAbsent(node.mode, key -> new STRtree()).insert(new Envelope(coord), node);
        }
        indexes.values().forEach(STRtree::build);
        named = nodes.values().stream()
                .filter(n -> connected[n.index] && !n.name.isBlank())
                .sorted(Comparator.comparing(Node::name).thenComparing(Node::id)).toList();
    }

    private static Metrics minMetrics(Metrics a, Metrics b) {
        return new Metrics(Math.min(a.km(), b.km()), Math.min(a.minutes(), b.minutes()),
                Math.min(a.price(), b.price()), Math.min(a.carbonKg(), b.carbonKg()), Math.min(a.risk(), b.risk()));
    }

    Node node(String id) { return nodesById.get(id); }
    List<Edge> outgoing(Node node) { return outgoing.get(node.index); }

    List<Node> find(String query, Mode mode, int limit) {
        String key = query.strip().toLowerCase(Locale.ROOT);
        Node exact = node(query.strip());
        if (exact != null && (mode == null || exact.mode == mode)) return List.of(exact);
        return named.stream().filter(n -> (mode == null || n.mode == mode)
                        && (n.name.toLowerCase(Locale.ROOT).contains(key) || n.id.toLowerCase(Locale.ROOT).contains(key)))
                .limit(limit).toList();
    }

    List<Edge> demoEdges() {
        return outgoing.stream().flatMap(List::stream)
                .filter(edge -> edge.mode != Mode.TRANSFER && !edge.id.endsWith("~reverse")).toList();
    }

    EnumSet<Mode> availableModes() {
        EnumSet<Mode> result = EnumSet.noneOf(Mode.class);
        result.addAll(edgeCounts.keySet());
        result.remove(Mode.TRANSFER);
        return result;
    }

    List<Candidate> nearest(Position point, Mode mode, double radius, int count, Predicate<Node> allowed) {
        STRtree index = indexes.get(mode);
        if (index == null) return List.of();

        Comparator<Candidate> order = Comparator.comparingDouble(Candidate::km).thenComparing(c -> c.node.id);
        var nearest = new java.util.PriorityQueue<>(count, order.reversed());
        org.locationtech.jts.index.ItemVisitor visitor = item -> {
            Node node = (Node) item;
            double km = Geo.km(point, node.position);
            if (km > radius || (nearest.size() == count && km > nearest.peek().km)
                    || nearest.stream().anyMatch(c -> c.node == node) || !allowed.test(node)) return;
            var candidate = new Candidate(node, km);
            if (nearest.size() < count) nearest.add(candidate);
            else if (order.compare(candidate, nearest.peek()) < 0) {
                nearest.poll();
                nearest.add(candidate);
            }
        };
        Geo.radiusEnvelopes(point, radius).forEach(bounds -> index.query(bounds, visitor));
        return nearest.stream().sorted(order).toList();
    }
}
