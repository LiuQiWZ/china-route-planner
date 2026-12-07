package cn.routeplanner;

import com.carrotsearch.hppc.IntDoubleHashMap;
import com.carrotsearch.hppc.IntIntHashMap;
import com.graphhopper.routing.ev.AverageSlope;
import com.graphhopper.routing.ev.BooleanEncodedValue;
import com.graphhopper.routing.ev.MaxSlope;
import com.graphhopper.routing.ev.DecimalEncodedValue;
import com.graphhopper.routing.ev.EnumEncodedValue;
import com.graphhopper.routing.ev.Hazmat;
import com.graphhopper.routing.ev.Hgv;
import com.graphhopper.routing.ev.MaxAxleLoad;
import com.graphhopper.routing.ev.MaxHeight;
import com.graphhopper.routing.ev.MaxLength;
import com.graphhopper.routing.ev.MaxWeight;
import com.graphhopper.routing.ev.MaxWidth;
import com.graphhopper.routing.ev.RoadClass;
import com.graphhopper.routing.ev.RoadEnvironment;
import com.graphhopper.routing.ev.Surface;
import com.graphhopper.routing.ev.Toll;
import com.graphhopper.routing.querygraph.VirtualEdgeIteratorState;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.util.EdgeIteratorState;
import com.graphhopper.util.FetchMode;
import com.graphhopper.util.GHUtility;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;

import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static cn.routeplanner.RoutingModel.*;

final class OsmRoadWeighting implements Weighting {
    private static final Map<String, Integer> TAGS = Map.of(
            "TOLL", 1, "HIGHWAY", 2, "FERRY", 4, "UNPAVED", 8, "HAZMAT_RESTRICTED", 16, "BRIDGE", 32, "TUNNEL", 64);
    private final SearchOptions options;
    private final Weighting turns;
    private final BooleanEncodedValue access;
    private final DecimalEncodedValue speed, height, width, length, weight, axle, averageSlope, maxSlope;
    private final EnumEncodedValue<RoadClass> roadClass;
    private final EnumEncodedValue<RoadEnvironment> environment;
    private final EnumEncodedValue<Surface> surface;
    private final EnumEncodedValue<Toll> toll;
    private final EnumEncodedValue<Hgv> hgv;
    private final EnumEncodedValue<Hazmat> hazmat;
    private final boolean freight, requireKnownLimits, distanceLandmarks;
    private final int excludedTags, requiredTags;
    private final IntIntHashMap alternativeEdges;
    private final long deadline;
    private final double[] riskRates = new double[RoadClass.values().length];
    private final double[] perKmWeights = new double[RoadClass.values().length];
    private final double[] classFactors = new double[RoadClass.values().length];
    private final boolean[] excludedClasses = new boolean[RoadClass.values().length];
    private final double priceRate, tollRate, carbonRate, timeFactor, modeFactor, distanceFloor, diversityRate;
    private final double weightedToll, weightedMinutes, scale;
    private final boolean supportsLandmarks;
    private final IntDoubleHashMap areaCosts = new IntDoubleHashMap();
    private int calls;

    OsmRoadWeighting(RoadGraph graph, RouteConfig.GraphHopper config, SearchOptions options,
                     Map<Integer, Integer> alternativeEdges, long deadline) {
        this.options = options;
        this.alternativeEdges = new IntIntHashMap(alternativeEdges.size());
        alternativeEdges.forEach(this.alternativeEdges::put);
        this.deadline = deadline;
        var hopper = graph.hopper();
        turns = hopper.createWeighting(hopper.getProfile(RoadGraph.PROFILE), new com.graphhopper.util.PMap());
        var ev = hopper.getEncodingManager();
        access = ev.getBooleanEncodedValue("car_access");
        speed = ev.getDecimalEncodedValue("car_average_speed");
        height = ev.getDecimalEncodedValue(MaxHeight.KEY);
        width = ev.getDecimalEncodedValue(MaxWidth.KEY);
        length = ev.getDecimalEncodedValue(MaxLength.KEY);
        weight = ev.getDecimalEncodedValue(MaxWeight.KEY);
        axle = ev.getDecimalEncodedValue(MaxAxleLoad.KEY);
        roadClass = ev.getEnumEncodedValue(RoadClass.KEY, RoadClass.class);
        environment = ev.getEnumEncodedValue(RoadEnvironment.KEY, RoadEnvironment.class);
        surface = ev.getEnumEncodedValue(Surface.KEY, Surface.class);
        toll = ev.getEnumEncodedValue(Toll.KEY, Toll.class);
        hgv = ev.getEnumEncodedValue(Hgv.KEY, Hgv.class);
        hazmat = ev.getEnumEncodedValue(Hazmat.KEY, Hazmat.class);

        var c = options.constraints;
        averageSlope = graph.hasElevation() ? ev.getDecimalEncodedValue(AverageSlope.KEY) : null;
        maxSlope = graph.hasElevation() ? ev.getDecimalEncodedValue(MaxSlope.KEY) : null;
        if (maxSlope == null && (c.maxSlopePercent() != null || options.ascentPenalty > 0)) {
            throw RouteException.bad("使用坡度或爬升限制前，需要启用并导入公路高程。");
        }
        freight = c.traveler() == Traveler.FREIGHT;
        requireKnownLimits = yes(c.requireKnownLimits()) && (c.heightM() != null || c.widthM() != null || c.lengthM() != null
                || c.weightT() != null || c.axleT() != null);
        rejectUnsupported(c);
        excludedTags = tagMask(c.excludedTags())
                | (yes(c.avoidTolls()) ? 1 : 0) | (yes(c.avoidHighways()) ? 2 : 0)
                | (yes(c.avoidFerries()) ? 4 : 0) | (yes(c.avoidUnpaved()) ? 8 : 0)
                | (yes(c.avoidBridges()) ? 32 : 0) | (yes(c.avoidTunnels()) ? 64 : 0);
        requiredTags = tagMask(c.requiredTags());
        if ((excludedTags & requiredTags) != 0) throw RouteException.bad("同一公路标签不能同时要求和排除");

        priceRate = config.pricePerKm();
        tollRate = config.tollPerKm();
        carbonRate = config.carbonKgPerKm();
        modeFactor = options.modeMultipliers.getOrDefault(Mode.ROAD, 1.0);
        timeFactor = options.timeMultipliers.getOrDefault(Mode.ROAD, 1.0);
        var risks = config.riskByRoadClass() == null ? Map.<String, Double>of() : config.riskByRoadClass();
        Arrays.fill(classFactors, 1);
        for (var entry : options.classMultipliers.entrySet()) classFactors[parseClass(entry.getKey()).ordinal()] = entry.getValue();
        if (c.excludedClasses() != null) {
            for (String key : c.excludedClasses()) excludedClasses[parseClass(key).ordinal()] = true;
        }
        var weights = options.weights;
        double baseKm = weights.km() + priceRate * weights.price() + carbonRate * weights.carbonKg();
        weightedToll = tollRate * weights.price();
        weightedMinutes = 60 * timeFactor * weights.minutes();
        for (RoadClass kind : RoadClass.values()) {
            int index = kind.ordinal();
            riskRates[index] = risks.getOrDefault(kind.toString(), config.riskPerKm());
            perKmWeights[index] = baseKm + riskRates[index] * weights.risk();
        }
        double minRisk = Arrays.stream(riskRates).min().orElse(0);
        double minClass = Arrays.stream(classFactors).min().orElse(1);
        var baseline = new Metrics(1, 60 * timeFactor / speed.getMaxStorableDecimal(), priceRate, carbonRate, minRisk);
        distanceFloor = baseline.dot(options.weights) * modeFactor * minClass / 1000;
        diversityRate = Math.max(0.001, 1000 * distanceFloor * 0.85);
        // Normalize the user's score so every edge is at least as costly as the landmark travel time.
        double costPerKm = new Metrics(1, 0, priceRate, carbonRate, minRisk).dot(options.weights);
        double unitsPerSecond = modeFactor * minClass * (options.weights.minutes() * timeFactor / 60
                + costPerKm * speed.getSmallestNonZeroValue() / 3600);
        distanceLandmarks = graph.hasDistanceLandmarks() && !avoidsHighways() && weights.minutes() == 0 && distanceFloor > 0;
        supportsLandmarks = distanceLandmarks || unitsPerSecond > 0;
        scale = distanceLandmarks ? distanceFloor : unitsPerSecond > 0 ? unitsPerSecond : 1;
    }

    private static RoadClass parseClass(String value) {
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        if (normalized.equals("expressway")) return RoadClass.MOTORWAY;
        try {
            return RoadClass.valueOf(normalized.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            throw RouteException.bad("未知 OSM 道路等级: " + value);
        }
    }

    private static int tagMask(Set<String> tags) {
        int result = 0;
        if (tags == null) return result;
        for (String tag : tags) {
            Integer mask = TAGS.get(tag.toUpperCase(Locale.ROOT));
            if (mask == null) throw RouteException.bad("OSM 公路暂不支持标签: " + tag);
            result |= mask;
        }
        return result;
    }

    private static void rejectUnsupported(Constraints c) {
        if (yes(c.requireAccessible()) || yes(c.hazardousCargo()) || c.emissionClass() != null
                || c.draftM() != null || c.excludedOperators() != null && !c.excludedOperators().isEmpty()) {
            throw RouteException.bad("OSM 公路缺少无障碍、危化品准入、排放等级、吃水或运营方的完整属性，请取消对应条件");
        }
    }

    private static boolean yes(Boolean value) { return Boolean.TRUE.equals(value); }

    @Override
    public double calcMinWeightPerDistance() { return distanceFloor / scale; }

    boolean supportsLandmarks() { return supportsLandmarks; }

    boolean usesDistanceLandmarks() { return distanceLandmarks; }

    boolean avoidsHighways() { return (excludedTags & 2) != 0; }

    double unscaledScore(double graphWeight) { return graphWeight * scale; }

    @Override
    public double calcEdgeWeight(EdgeIteratorState edge, boolean reverse) {
        if ((++calls & 1023) == 0 && System.nanoTime() >= deadline) throw RouteException.timeout("公路");
        if (!(reverse ? edge.getReverse(access) : edge.get(access))) return Double.POSITIVE_INFINITY;
        double velocity = reverse ? edge.getReverse(speed) : edge.get(speed);
        if (velocity <= 0) return Double.POSITIVE_INFINITY;
        double km = edge.getDistance() / 1000;
        RoadClass kind = edge.get(roadClass);
        if (!allowed(edge, kind, km)) return Double.POSITIVE_INFINITY;
        double penalty = areaPenalty(edge);
        if (!Double.isFinite(penalty)) return penalty;
        int roadKind = kind.ordinal();
        double rate = perKmWeights[roadKind] + weightedMinutes / velocity;
        if (weightedToll != 0 && isTolled(edge)) rate += weightedToll;
        double score = km * rate * modeFactor * classFactors[roadKind];
        if (options.ascentPenalty > 0) {
            double uphill = reverse ? edge.getReverse(averageSlope) : edge.get(averageSlope);
            score += options.ascentPenalty * Math.max(0, uphill) * km / 10;
        }
        return (score + penalty + (alternativeEdges.isEmpty() ? 0 : diversityPenalty(baseEdgeId(edge), km))) / scale;
    }

    private boolean allowed(EdgeIteratorState edge, RoadClass kind, double km) {
        if (excludedClasses[kind.ordinal()]) return false;
        var c = options.constraints;
        if (c.excludedEdgeIds() != null && !c.excludedEdgeIds().isEmpty()
                && c.excludedEdgeIds().contains("osm-" + baseEdgeId(edge))) return false;
        if (c.maxEdgeRisk() != null && km * riskRates[kind.ordinal()] > c.maxEdgeRisk()) return false;
        if (c.heightM() != null && c.heightM() > edge.get(height)
                || c.widthM() != null && c.widthM() > edge.get(width)
                || c.lengthM() != null && c.lengthM() > edge.get(length)
                || c.weightT() != null && c.weightT() > edge.get(weight)
                || c.axleT() != null && c.axleT() > edge.get(axle)) return false;
        if (c.maxSlopePercent() != null && maxSlope(edge) > c.maxSlopePercent()) return false;
        if (requireKnownLimits) {
            var kindOfRoad = edge.get(environment);
            if ((kindOfRoad == RoadEnvironment.BRIDGE || kindOfRoad == RoadEnvironment.TUNNEL)
                    && (c.heightM() != null && !Double.isFinite(edge.get(height))
                        || c.widthM() != null && !Double.isFinite(edge.get(width))
                        || c.lengthM() != null && !Double.isFinite(edge.get(length))
                        || c.weightT() != null && !Double.isFinite(edge.get(weight))
                        || c.axleT() != null && !Double.isFinite(edge.get(axle)))) return false;
        }
        if (freight && (edge.get(hgv) == Hgv.NO || edge.get(hgv) == Hgv.AGRICULTURAL)) return false;
        if ((excludedTags | requiredTags) == 0) return true;
        int present = tags(edge, kind);
        return (present & excludedTags) == 0 && (present & requiredTags) == requiredTags;
    }

    RouteFeature feature(EdgeIteratorState edge, int first, int last, double km) {
        var kind = edge.get(environment);
        if (kind != RoadEnvironment.BRIDGE && kind != RoadEnvironment.TUNNEL && kind != RoadEnvironment.FERRY) return null;
        return new RouteFeature(kind.name(), edge.getName(), first, last, km,
                known(edge.get(height)), known(edge.get(weight)), null);
    }

    double maxSlope(EdgeIteratorState edge) {
        // The elevation importer skips grade for segments shorter than eight metres.
        return maxSlope == null || edge.getDistance() < 8 && !(edge instanceof VirtualEdgeIteratorState)
                ? 0 : Math.abs(edge.get(maxSlope));
    }

    private static Double known(double limit) { return Double.isFinite(limit) ? limit : null; }

    private int tags(EdgeIteratorState edge, RoadClass kind) {
        int present = 0;
        if (isTolled(edge)) present |= 1;
        if (kind == RoadClass.MOTORWAY) present |= 2;
        switch (edge.get(environment)) {
            case FERRY -> present |= 4;
            case BRIDGE -> present |= 32;
            case TUNNEL -> present |= 64;
            default -> { }
        }
        Surface ground = edge.get(surface);
        if (ground.ordinal() >= Surface.UNPAVED.ordinal() && ground != Surface.OTHER) present |= 8;
        if (edge.get(hazmat) == Hazmat.NO) present |= 16;
        return present;
    }

    private boolean isTolled(EdgeIteratorState edge) {
        Toll value = edge.get(toll);
        return value == Toll.ALL || freight && value == Toll.HGV;
    }

    Metrics metrics(EdgeIteratorState edge, double km, double minutes) {
        double price = km * (priceRate + (isTolled(edge) ? tollRate : 0));
        return new Metrics(km, minutes, price, km * carbonRate, km * riskRates[edge.get(roadClass).ordinal()]);
    }

    double diversityPenalty(int id, double km) { return km * diversityRate * alternativeEdges.get(id); }

    private double areaPenalty(EdgeIteratorState edge) {
        if (!options.avoidance.hasRoadAreas()) return 0;
        int id = edge.getEdge();
        if (areaCosts.containsKey(id)) return areaCosts.get(id);
        var geometry = edge.fetchWayGeometry(FetchMode.ALL);
        var bounds = new Envelope();
        for (int i = 0; i < geometry.size(); i++) bounds.expandToInclude(geometry.getLon(i), geometry.getLat(i));
        double penalty = options.avoidance.roadPenalty(bounds, () -> {
            var points = new Coordinate[geometry.size()];
            for (int i = 0; i < points.length; i++) points[i] = new Coordinate(geometry.getLon(i), geometry.getLat(i));
            return bounds.getDiameter() == 0 ? Geo.FACTORY.createPoint(points[0]) : Geo.FACTORY.createLineString(points);
        });
        // Virtual edges can be rebuilt between requests. This cache belongs to one GraphHopper call.
        areaCosts.put(id, penalty);
        return penalty;
    }

    private static int baseEdgeId(EdgeIteratorState edge) {
        return edge instanceof VirtualEdgeIteratorState virtual
                ? GHUtility.getEdgeFromEdgeKey(virtual.getOriginalEdgeKey()) : edge.getEdge();
    }

    @Override
    public long calcEdgeMillis(EdgeIteratorState edge, boolean reverse) {
        double kmh = reverse ? edge.getReverse(speed) : edge.get(speed);
        return Math.round(edge.getDistance() * 3600 * timeFactor / kmh);
    }

    @Override
    public double calcTurnWeight(int in, int via, int out) {
        double seconds = turns.calcTurnWeight(in, via, out);
        return Double.isFinite(seconds) ? seconds * timeFactor / 60 * options.weights.minutes() * modeFactor / scale : seconds;
    }

    @Override
    public long calcTurnMillis(int in, int via, int out) {
        return Math.round(turns.calcTurnMillis(in, via, out) * timeFactor);
    }

    @Override
    public boolean hasTurnCosts() { return true; }

    @Override
    public String getName() { return "routeplanner"; }
}
