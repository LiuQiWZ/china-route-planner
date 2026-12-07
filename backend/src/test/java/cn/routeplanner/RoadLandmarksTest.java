package cn.routeplanner;

import com.graphhopper.GHRequest;
import com.graphhopper.routing.ev.RoadClass;
import com.graphhopper.util.shapes.GHPoint;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;

import static cn.routeplanner.RoutingModel.*;
import static org.assertj.core.api.Assertions.*;

class RoadLandmarksTest {
    @TempDir Path directory;

    @Test
    void bindsRoadConfigurationIncludingOptionalIndexSwitch() {
        var source = new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(Map.of(
                "route.graphhopper.osm-path", "national.osm.pbf",
                "route.graphhopper.cache-directory", "graph-cache",
                "route.graphhopper.landmarks-enabled", "true",
                "route.graphhopper.avoid-highways-landmarks-enabled", "true",
                "route.graphhopper.distance-landmarks-enabled", "true",
                "route.graphhopper.extra-places-path", "places.geojson.gz"));
        var config = new org.springframework.boot.context.properties.bind.Binder(source)
                .bind("route", org.springframework.boot.context.properties.bind.Bindable.of(RouteConfig.class)).get();
        assertThat(config.graphhopper().osmPath()).isEqualTo("national.osm.pbf");
        assertThat(config.graphhopper().cacheDirectory()).isEqualTo("graph-cache");
        assertThat(config.graphhopper().landmarksEnabled()).isTrue();
        assertThat(config.graphhopper().avoidHighwaysLandmarksEnabled()).isTrue();
        assertThat(config.graphhopper().distanceLandmarksEnabled()).isTrue();
        assertThat(config.graphhopper().extraPlacesPath()).isEqualTo("places.geojson.gz");
    }

    @Test
    void specializedIndexMatchesExactSearchAvoidsMotorwaysAndReloads() throws Exception {
        Path input = directory.resolve("grid.osm");
        var osm = new StringBuilder("<osm version=\"0.6\" generator=\"landmark-test\">");
        for (int y = 0; y < 5; y++) for (int x = 0; x < 5; x++) {
            osm.append("<node id=\"").append(1 + y * 5 + x).append("\" lat=\"").append(30 + y * .01)
                    .append("\" lon=\"").append(120 + x * .01).append("\"/>");
        }
        int way = 100;
        for (int y = 0; y < 5; y++) for (int x = 0; x < 5; x++) {
            int id = 1 + y * 5 + x;
            if (x < 4) appendWay(osm, way++, id, id + 1, "primary", 40);
            if (y < 4) appendWay(osm, way++, id, id + 5, "primary", 40);
        }
        appendWay(osm, way, 1, 25, "motorway", 100);
        Files.writeString(input, osm.append("</osm>").toString());
        var search = new RouteConfig.Search(20, 30, 10000, 5000, 5000, 2, Map.of(Mode.ROAD, 2.0), null, null, null, null);
        var rates = new RouteConfig.GraphHopper(input.toString(), directory.resolve("cache").toString(), "RAM_STORE",
                0, true, null, null, .65, .45, .18, .01, Map.of(), 40, null, null, true, true);
        var config = new RouteConfig(null, null, search, rates);
        for (int load = 0; load < 2; load++) {
            var graph = new RoadGraph(config);
            try {
                var mapper = JsonMapper.builder().build();
                for (String objective : List.of("FASTEST", "SHORTEST", "CHEAPEST")) {
                    var request = mapper.readValue("""
                            {"modes":["ROAD"],"stops":[{"lon":120,"lat":30},{"lon":120.04,"lat":30.04}],
                             "objective":"%s","constraints":{"avoidHighways":true}}
                            """.formatted(objective), Request.class);
                    var options = new SearchOptions(request, search);
                    var weighting = new OsmRoadWeighting(graph, rates, options, Map.of(), Long.MAX_VALUE);
                    var exact = query(graph, weighting, true);
                    var accelerated = query(graph, weighting, false);
                    assertThat(accelerated.getRouteWeight()).isCloseTo(exact.getRouteWeight(), within(1e-6));
                    assertThat(accelerated.getDistance()).isCloseTo(exact.getDistance(), within(.001));
                    var roadClass = graph.hopper().getEncodingManager().getEnumEncodedValue(RoadClass.KEY, RoadClass.class);
                    assertThat(accelerated.getPathDetails().get("edge_id")).allSatisfy(detail -> {
                        int id = ((Number) detail.getValue()).intValue();
                        assertThat(graph.hopper().getBaseGraph().getEdgeIteratorState(id, Integer.MIN_VALUE).get(roadClass))
                                .isNotEqualTo(RoadClass.MOTORWAY);
                    });
                }
                var shortest = mapper.readValue("""
                        {"objective":"SHORTEST","stops":[{"lon":120,"lat":30},{"lon":120.04,"lat":30.04}]}
                        """, Request.class);
                var distance = new OsmRoadWeighting(graph, rates, new SearchOptions(shortest, search), Map.of(), Long.MAX_VALUE);
                assertThat(distance.usesDistanceLandmarks()).isTrue();
                var exactDistance = query(graph, distance, true);
                var indexedDistance = query(graph, distance, false);
                assertThat(indexedDistance.getRouteWeight()).isCloseTo(exactDistance.getRouteWeight(), within(1e-6));
                assertThat(indexedDistance.getDistance()).isCloseTo(exactDistance.getDistance(), within(.001));
                var regular = mapper.readValue("""
                        {"stops":[{"lon":120,"lat":30},{"lon":120.04,"lat":30.04}]}
                        """, Request.class);
                var normal = new OsmRoadWeighting(graph, rates, new SearchOptions(regular, search), Map.of(), Long.MAX_VALUE);
                assertThat(query(graph, normal, false).getDistance()).isLessThan(6500);
            } finally { graph.close(); }
        }
    }

    private static com.graphhopper.ResponsePath query(RoadGraph graph, OsmRoadWeighting weighting, boolean exact) {
        var query = new GHRequest(List.of(new GHPoint(30, 120), new GHPoint(30.04, 120.04)))
                .setProfile(RoadGraph.PROFILE).setAlgorithm(exact ? "dijkstrabi" : "astarbi")
                .setPathDetails(List.of("edge_id"));
        query.putHint(RoadGraph.REQUEST_WEIGHTING, weighting);
        query.putHint("lm.disable", exact);
        var response = graph.hopper().route(query);
        assertThat(response.getErrors()).isEmpty();
        return response.getBest();
    }

    private static void appendWay(StringBuilder xml, int id, int from, int to, String kind, int speed) {
        xml.append("<way id=\"").append(id).append("\"><nd ref=\"").append(from).append("\"/><nd ref=\"")
                .append(to).append("\"/><tag k=\"highway\" v=\"").append(kind)
                .append("\"/><tag k=\"oneway\" v=\"no\"/><tag k=\"maxspeed\" v=\"").append(speed).append("\"/></way>");
    }
}
