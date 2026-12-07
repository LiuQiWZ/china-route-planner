package cn.routeplanner;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import static cn.routeplanner.NetworkGraph.Edge;
import static cn.routeplanner.RoutingModel.*;

final class SearchOptions {
    private static final Constraints NO_CONSTRAINTS = new Constraints(
            null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
            null, null, null, null, null, null,
            null, null, null, null, null);

    final Set<Mode> modes;
    final Metrics weights;
    final Constraints constraints;
    final Map<Mode, Double> modeMultipliers;
    final Map<String, Double> classMultipliers;
    final Map<Mode, Double> timeMultipliers;
    final Map<Mode, Double> snapRadii;
    final double transferPenalty;
    final double snapPenalty;
    final double ascentPenalty;
    final int snapCandidates;
    final int alternatives;
    final double maxOverlap;
    final int maxTransfers;
    final boolean limitedTransfers;
    final boolean requireMarkedWaterways;
    final Avoidance avoidance;
    private final java.util.List<Mode> legModes;

    SearchOptions(Request request, RouteConfig.Search settings) {
        modes = request.modes() == null ? Set.of(Mode.ROAD) : modes(request.modes(), false);
        if (modes.isEmpty()) throw RouteException.bad("至少选择一种交通方式");
        legModes = request.legModes();
        if (legModes != null) {
            if (request.stops() == null || legModes.size() != request.stops().size() - 1) {
                throw RouteException.bad("每程交通方式数量应等于停靠点数量减一");
            }
            for (Mode mode : legModes) {
                if (mode != null && (mode == Mode.TRANSFER || !modes.contains(mode))) {
                    throw RouteException.bad("每程交通方式须包含在全局选择中");
                }
            }
        }
        weights = weights(request.objective(), request.weights());
        constraints = request.constraints() == null ? NO_CONSTRAINTS : request.constraints();
        validateConstraints(constraints);
        requireMarkedWaterways = yes(settings.requireMarkedWaterways());
        limitedTransfers = modes.size() > 1 && constraints.maxTransfers() != null;
        maxTransfers = modes.size() == 1 ? 0 : integer(constraints.maxTransfers(), Integer.MAX_VALUE, 0, 32, "最大换乘次数");

        var preferences = request.preferences() == null ? new Preferences(null, null, null, null, null, null) : request.preferences();
        modeMultipliers = modeValues(preferences.modeMultipliers(), true, 0.01, 100, "交通方式倍率");
        timeMultipliers = modeValues(preferences.timeMultipliers(), true, 0.01, 100, "时间倍率");
        classMultipliers = preferences.classMultipliers() == null ? Map.of() : preferences.classMultipliers();
        strings(classMultipliers.keySet(), "线路等级");
        classMultipliers.values().forEach(value -> number(value, Double.NaN, 0.01, 100, "线路等级倍率"));
        transferPenalty = number(preferences.transferPenalty(), 15, 0, 1e6, "换乘惩罚");
        snapPenalty = number(preferences.snapPenaltyPerKm(), 10, 0, 1e6, "吸附惩罚");
        ascentPenalty = number(preferences.ascentPenaltyPer100M(), 0, 0, 1e6, "每百米爬升惩罚");
        number(constraints.maxSlopePercent(), 0, 0, 100, "最大坡度");

        var radii = new EnumMap<Mode, Double>(Mode.class);
        radii.putAll(modeValues(settings.defaultSnapKm(), false, 0, 300, "服务端吸附半径"));
        radii.putAll(modeValues(request.snapRadiusKm(), false, 0, 300, "吸附半径"));
        snapRadii = Map.copyOf(radii);
        snapCandidates = integer(request.snapCandidatesPerMode(), 3, 1, 12, "每种方式的吸附候选数");
        alternatives = integer(request.alternatives(), 1, 1, 4, "路线条数");
        maxOverlap = number(request.maxAlternativeOverlap(), 0.8, 0, 1, "备选路线重合比例");
        avoidance = new Avoidance(request.avoidAreas(), settings);
    }

    Metrics effectiveMetrics(Edge edge) {
        var metric = edge.metrics();
        double factor = timeMultipliers.getOrDefault(edge.mode(), 1.0);
        return factor == 1 ? metric
                : new Metrics(metric.km(), metric.minutes() * factor, metric.price(), metric.carbonKg(), metric.risk());
    }

    Mode legMode(int leg) { return legModes == null ? null : legModes.get(leg); }

    boolean allowsOnLeg(Edge edge, int leg) {
        Mode selected = legMode(leg);
        return selected == null || edge.mode() == Mode.TRANSFER || edge.mode() == selected
                || selected != Mode.ROAD && edge.mode() == Mode.ROAD;
    }

    double score(Edge edge) {
        return effectiveMetrics(edge).dot(weights) * modeMultipliers.getOrDefault(edge.mode(), 1.0)
                * classMultipliers.getOrDefault(edge.edgeClass(), 1.0)
                + (edge.mode() == Mode.TRANSFER ? transferPenalty : 0);
    }

    double scoreFloor(NetworkGraph graph) {
        double minClass = classMultipliers.values().stream().mapToDouble(Double::doubleValue).min().orElse(1);
        double minimum = Double.POSITIVE_INFINITY;
        for (var entry : graph.metricFloors.entrySet()) {
            Mode mode = entry.getKey();
            if (mode != Mode.TRANSFER && !modes.contains(mode) || mode == Mode.TRANSFER && maxTransfers == 0) continue;
            var m = entry.getValue();
            var adjusted = new Metrics(m.km(), m.minutes() * timeMultipliers.getOrDefault(mode, 1.0),
                    m.price(), m.carbonKg(), m.risk());
            minimum = Math.min(minimum, adjusted.dot(weights) * Math.min(1, minClass)
                    * modeMultipliers.getOrDefault(mode, 1.0));
        }
        return Double.isFinite(minimum) ? minimum * (1 - 1e-10) : 0;
    }

    boolean allows(Edge edge) {
        return allows(edge, requireMarkedWaterways);
    }

    boolean allowsWaterSurface(Edge edge) {
        return allows(edge, false);
    }

    private boolean allows(Edge edge, boolean markedWaterwaysOnly) {
        if (!modes.contains(edge.from().mode()) || !modes.contains(edge.to().mode())) return false;
        if (edge.mode() == Mode.TRANSFER && maxTransfers == 0) return false;
        var tags = edge.tags();
        if (edge.waterDock()) return edge.geometry().stream().allMatch(edge.from().position()::equals);
        if (edge.mode() == Mode.WATER && markedWaterwaysOnly
                && (tags.contains("NAVIGABILITY_UNKNOWN") || !(tags.contains("NAVIGABLE_WATER") || tags.contains("FERRY")))) {
            return false;
        }
        if (yes(constraints.avoidTolls()) && tags.contains("TOLL")
                || yes(constraints.avoidHighways()) && tags.contains("HIGHWAY")
                || yes(constraints.avoidFerries()) && tags.contains("FERRY")
                || yes(constraints.avoidUnpaved()) && tags.contains("UNPAVED")
                || yes(constraints.avoidBridges()) && tags.contains("BRIDGE")
                || yes(constraints.avoidTunnels()) && tags.contains("TUNNEL")
                || yes(constraints.requireNavigableWater()) && tags.contains("NAVIGABILITY_UNKNOWN")
                || contains(constraints.excludedEdgeIds(), edge.id())
                || contains(constraints.excludedClasses(), edge.edgeClass())
                || contains(constraints.excludedOperators(), edge.operator())
                || constraints.excludedTags() != null && !Collections.disjoint(constraints.excludedTags(), tags)
                || constraints.requiredTags() != null && !tags.containsAll(constraints.requiredTags())
                || constraints.maxEdgeRisk() != null && edge.metrics().risk() > constraints.maxEdgeRisk()) return false;
        var limits = edge.limits();
        if (yes(constraints.requireAccessible()) && (limits == null || !yes(limits.accessible()))) return false;
        if (yes(constraints.hazardousCargo()) && (limits == null || !yes(limits.hazardousAllowed()))) return false;
        if (yes(constraints.requireKnownLimits()) && (tags.contains("BRIDGE") || tags.contains("TUNNEL")
                || edge.mode() == Mode.WATER && !tags.contains("STATION_LINK")) && !hasRequiredLimits(limits)) return false;
        if (limits == null) return true;
        return within(constraints.heightM(), limits.heightM())
                && within(constraints.widthM(), limits.widthM())
                && within(constraints.lengthM(), limits.lengthM())
                && within(constraints.weightT(), limits.weightT())
                && within(constraints.axleT(), limits.axleT())
                && within(constraints.draftM(), limits.draftM())
                && (constraints.emissionClass() == null || limits.minEmissionClass() == null
                    || constraints.emissionClass() >= limits.minEmissionClass())
                && (constraints.traveler() == null || limits.travelers() == null
                    || limits.travelers().contains(constraints.traveler()));
    }

    private boolean hasRequiredLimits(NetworkGraph.Limits limits) {
        return known(constraints.heightM(), limits == null ? null : limits.heightM())
                && known(constraints.widthM(), limits == null ? null : limits.widthM())
                && known(constraints.lengthM(), limits == null ? null : limits.lengthM())
                && known(constraints.weightT(), limits == null ? null : limits.weightT())
                && known(constraints.axleT(), limits == null ? null : limits.axleT())
                && known(constraints.draftM(), limits == null ? null : limits.draftM());
    }

    private static boolean known(Double requested, Double limit) { return requested == null || limit != null; }
    private static boolean within(Double value, Double maximum) { return value == null || maximum == null || value <= maximum; }
    private static boolean yes(Boolean value) { return Boolean.TRUE.equals(value); }
    private static boolean contains(Set<String> set, String key) { return set != null && set.contains(key); }

    static Set<Mode> modes(Set<Mode> values, boolean allowTransfer) {
        if (values == null || values.isEmpty()) return Set.of();
        var result = EnumSet.noneOf(Mode.class);
        for (Mode mode : values) {
            if (mode == null || mode == Mode.TRANSFER && !allowTransfer) throw RouteException.bad("交通方式无效");
            result.add(mode);
        }
        return Collections.unmodifiableSet(result);
    }

    private static Metrics weights(Objective objective, Weights custom) {
        return switch (objective == null ? Objective.FASTEST : objective) {
            case FASTEST -> new Metrics(0, 1, 0, 0, 0);
            case SHORTEST -> new Metrics(1, 0, 0, 0, 0);
            case CHEAPEST -> new Metrics(0, 0, 1, 0, 0);
            case LOW_CARBON -> new Metrics(0, 0, 0, 1, 0);
            case LOW_RISK -> new Metrics(0, 0, 0, 0, 1);
            case BALANCED -> new Metrics(0.2, 1, 0.15, 0.4, 15);
            case CUSTOM -> {
                if (custom == null) throw RouteException.bad("自定义目标须提供 weights");
                var weights = new Metrics(weight(custom.km()), weight(custom.minutes()), weight(custom.price()),
                        weight(custom.carbonKg()), weight(custom.risk()));
                if (weights.dot(new Metrics(1, 1, 1, 1, 1)) == 0) throw RouteException.bad("至少一个目标权重须大于零");
                yield weights;
            }
        };
    }

    private static double weight(Double value) { return number(value, 0, 0, 1e6, "目标权重"); }

    private static Map<Mode, Double> modeValues(Map<Mode, Double> values, boolean allowTransfer,
                                                double min, double max, String label) {
        if (values == null) return Map.of();
        modes(values.keySet(), allowTransfer);
        for (var value : values.values()) number(value, Double.NaN, min, max, label);
        return values;
    }

    private static void validateConstraints(Constraints c) {
        for (var value : new Double[]{c.heightM(), c.widthM(), c.lengthM(), c.weightT(), c.axleT(), c.draftM()}) {
            number(value, 0.001, 0.001, 1e9, "载具尺寸或载重");
        }
        number(c.maxEdgeRisk(), 0, 0, 1e9, "单边最大风险");
        integer(c.emissionClass(), 0, 0, 100, "排放等级");
        integer(c.maxTransfers(), 0, 0, 32, "最大换乘次数");
        strings(c.excludedEdgeIds(), "排除边 ID");
        strings(c.excludedClasses(), "排除线路等级");
        strings(c.excludedOperators(), "排除运营方");
        strings(c.excludedTags(), "排除标签");
        strings(c.requiredTags(), "必需标签");
    }

    private static void strings(Set<String> values, String label) {
        if (values == null) return;
        if (values.size() > 5000 || values.stream().anyMatch(s -> s == null || s.isBlank() || s.length() > 160)) {
            throw RouteException.bad(label + "包含无效值或条目过多");
        }
    }

    static double number(Double value, double fallback, double min, double max, String label) {
        double n = value == null ? fallback : value;
        if (!Double.isFinite(n) || n < min || n > max) throw RouteException.bad(label + "必须在 " + min + " 到 " + max + " 之间");
        return n;
    }

    static int integer(Integer value, int fallback, int min, int max, String label) {
        if (value == null) return fallback;
        if (value < min || value > max) throw RouteException.bad(label + "必须在 " + min + " 到 " + max + " 之间");
        return value;
    }
}
