package cn.routeplanner;

import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("route")
public record RouteConfig(Network network, MapLayer map, Search search, GraphHopper graphhopper, OpenWater openWater) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public RouteConfig {}

    public RouteConfig(Network network, MapLayer map, Search search, GraphHopper graphhopper) {
        this(network, map, search, graphhopper, null);
    }

    public record OpenWater(String oceanAreasPath, Double minGridKm, Double maxGridKm, Double searchMarginKm,
                            Double speedKmh, Double pricePerKm, Double carbonKgPerKm, Double riskPerKm) {}
    public record Network(String road, String rail, String air, String water, String transfers, boolean demoWhenEmpty,
                          Map<RoutingModel.Mode, List<String>> exampleStopIds) {}

    public record GraphHopper(String osmPath, String cacheDirectory, String storage, int minNetworkSize, boolean landmarksEnabled,
                              String placesPath, List<String> exampleStopIds, double pricePerKm, double tollPerKm, double carbonKgPerKm,
                              double riskPerKm, Map<String, Double> riskByRoadClass, Integer snapSearchRings, Elevation elevation,
                              String extraPlacesPath, Boolean avoidHighwaysLandmarksEnabled, Boolean distanceLandmarksEnabled) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public GraphHopper {}

        public GraphHopper(String osmPath, String cacheDirectory, String storage, int minNetworkSize, boolean landmarksEnabled,
                           String placesPath, List<String> exampleStopIds, double pricePerKm, double tollPerKm, double carbonKgPerKm,
                           double riskPerKm, Map<String, Double> riskByRoadClass, Integer snapSearchRings, Elevation elevation,
                           String extraPlacesPath, Boolean avoidHighwaysLandmarksEnabled) {
            this(osmPath, cacheDirectory, storage, minNetworkSize, landmarksEnabled, placesPath, exampleStopIds,
                    pricePerKm, tollPerKm, carbonKgPerKm, riskPerKm, riskByRoadClass, snapSearchRings, elevation,
                    extraPlacesPath, avoidHighwaysLandmarksEnabled, null);
        }

        public GraphHopper(String osmPath, String cacheDirectory, String storage, int minNetworkSize, boolean landmarksEnabled,
                           String placesPath, List<String> exampleStopIds, double pricePerKm, double tollPerKm, double carbonKgPerKm,
                           double riskPerKm, Map<String, Double> riskByRoadClass, Integer snapSearchRings, Elevation elevation,
                           String extraPlacesPath) {
            this(osmPath, cacheDirectory, storage, minNetworkSize, landmarksEnabled, placesPath, exampleStopIds,
                    pricePerKm, tollPerKm, carbonKgPerKm, riskPerKm, riskByRoadClass, snapSearchRings, elevation, extraPlacesPath, null);
        }
    }

    public record Elevation(String provider, String cacheDirectory, String baseUrl, Boolean interpolate,
                            Double samplingMeters) {}

    public record MapLayer(String tileUrl, String tileDirectory, String tileFormat, String tileAttribution,
                           String overlayPath, List<Double> center, int zoom, int maxZoom, Integer tileMaxNativeZoom, boolean tileParentFallback,
                           String waterAreasPath) {}

    public record Search(int maxStops, int maxAreas, int maxAreaVertices, int maxVisitedStates, long timeoutMs,
                         int concurrentSearches, Map<RoutingModel.Mode, Double> defaultSnapKm,
                         Integer mixedStationCandidates, Double maxRoadConnectorKm, Double transferMinutes,
                         Boolean requireMarkedWaterways) {}
}
