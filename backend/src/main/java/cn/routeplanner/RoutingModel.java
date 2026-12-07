package cn.routeplanner;

import java.util.List;
import java.util.Map;
import java.util.Set;

public final class RoutingModel {
    private RoutingModel() {}

    public enum Mode { ROAD, RAIL, AIR, WATER, TRANSFER }
    public enum Objective { FASTEST, SHORTEST, CHEAPEST, LOW_CARBON, LOW_RISK, BALANCED, CUSTOM }
    public enum Traveler { PASSENGER, FREIGHT }
    public enum AvoidPolicy { BLOCK, PENALIZE }

    public record Position(double lon, double lat) {}
    public record Stop(String nodeId, Double lon, Double lat, Set<Mode> modes) {}

    public record Metrics(double km, double minutes, double price, double carbonKg, double risk) {
        static final Metrics ZERO = new Metrics(0, 0, 0, 0, 0);

        Metrics plus(Metrics other) {
            return new Metrics(km + other.km, minutes + other.minutes, price + other.price,
                    carbonKg + other.carbonKg, risk + other.risk);
        }

        Metrics scale(double factor) {
            return new Metrics(km * factor, minutes * factor, price * factor, carbonKg * factor, risk * factor);
        }

        double dot(Metrics other) {
            return km * other.km + minutes * other.minutes + price * other.price
                    + carbonKg * other.carbonKg + risk * other.risk;
        }
    }

    public record Constraints(
            Boolean avoidTolls, Boolean avoidHighways, Boolean avoidFerries, Boolean avoidUnpaved,
            Boolean requireAccessible, Boolean hazardousCargo, Traveler traveler,
            Double heightM, Double widthM, Double lengthM, Double weightT, Double axleT, Double draftM,
            Integer emissionClass, Double maxEdgeRisk, Integer maxTransfers,
            Set<String> excludedEdgeIds, Set<String> excludedClasses, Set<String> excludedOperators,
            Set<String> excludedTags, Set<String> requiredTags,
            Boolean avoidBridges, Boolean avoidTunnels, Double maxSlopePercent,
            Boolean requireKnownLimits, Boolean requireNavigableWater
    ) {}

    public record Preferences(
            Map<Mode, Double> modeMultipliers, Map<String, Double> classMultipliers,
            Map<Mode, Double> timeMultipliers, Double transferPenalty, Double snapPenaltyPerKm,
            Double ascentPenaltyPer100M
    ) {}

    public record Area(String name, AvoidPolicy policy, Set<Mode> modes, Double penalty,
                       List<List<List<Double>>> rings) {}

    public record Weights(Double km, Double minutes, Double price, Double carbonKg, Double risk) {}

    public record Request(
            List<Stop> stops, Set<Mode> modes, Objective objective, Weights weights,
            Constraints constraints, Preferences preferences, List<Area> avoidAreas,
            Map<Mode, Double> snapRadiusKm, Integer snapCandidatesPerMode,
            Integer alternatives, Double maxAlternativeOverlap, List<Mode> legModes
    ) {
        public Request(List<Stop> stops, Set<Mode> modes, Objective objective, Weights weights,
                       Constraints constraints, Preferences preferences, List<Area> avoidAreas,
                       Map<Mode, Double> snapRadiusKm, Integer snapCandidatesPerMode,
                       Integer alternatives, Double maxAlternativeOverlap) {
            this(stops, modes, objective, weights, constraints, preferences, avoidAreas, snapRadiusKm,
                    snapCandidatesPerMode, alternatives, maxAlternativeOverlap, null);
        }
    }

    public record SnappedStop(int index, String nodeId, String name, Mode mode,
                              Position requested, Position snapped, double snapKm) {}

    public record ElevationSample(double km, double elevationM) {}

    public record ElevationProfile(double ascentM, double descentM, double minM, double maxM,
                                   double maxSlopePercent, List<ElevationSample> samples) {}

    public record RouteFeature(String kind, String name, int start, int end, double km,
                               Double heightM, Double weightT, Double draftM) {}

    public record Segment(int leg, Mode mode, String from, String to, Metrics metrics,
                          List<String> edgeIds, List<Position> geometry,
                          List<RouteFeature> features, ElevationProfile elevation) {
        public Segment(int leg, Mode mode, String from, String to, Metrics metrics,
                       List<String> edgeIds, List<Position> geometry) {
            this(leg, mode, from, to, metrics, edgeIds, geometry, List.of(), null);
        }
    }

    public record Route(Metrics metrics, double score, int transfers, List<SnappedStop> stops,
                        List<Segment> segments) {}

    public record Result(String dataset, List<Route> routes, int visitedStates, List<String> warnings) {}
}
