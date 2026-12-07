package cn.routeplanner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import static cn.routeplanner.RoutingModel.*;
import static org.assertj.core.api.Assertions.*;

class OsmRoadPlannerTest {
    private static final ObjectMapper JSON = JsonMapper.builder().build();
    @TempDir
    static Path directory;
    private static RoadGraph graph;
    private static OsmRoadPlanner planner;
    private static RouteConfig config;
    private static RoadPlaces places;

    @BeforeAll
    static void importNetwork() throws IOException {
        Path input = directory.resolve("fixture.osm");
        Files.writeString(input, """
                <osm version="0.6" generator="route-planner-test">
                  <node id="1" lat="30.000" lon="120.000"/>
                  <node id="2" lat="30.000" lon="120.010"/>
                  <node id="3" lat="30.000" lon="120.020"/>
                  <node id="4" lat="30.010" lon="120.010"/>
                  <node id="5" lat="30.010" lon="120.020"/>
                  <node id="6" lat="30.014" lon="120.010"/>
                  <node id="7" lat="29.990" lon="120.020"/>
                  <node id="8" lat="29.990" lon="120.005"/>
                  <way id="101">
                    <nd ref="1"/><nd ref="2"/><nd ref="3"/>
                    <tag k="highway" v="primary"/><tag k="oneway" v="yes"/><tag k="toll" v="yes"/>
                    <tag k="maxspeed" v="80"/><tag k="maxheight" v="3.5"/><tag k="name" v="测试大道"/><tag k="ref" v="G101"/><tag k="bridge" v="yes"/>
                  </way>
                  <way id="102">
                    <nd ref="1"/><nd ref="4"/><nd ref="5"/><nd ref="3"/>
                    <tag k="highway" v="secondary"/><tag k="maxspeed" v="40"/>
                  </way>
                  <way id="103">
                    <nd ref="4"/><nd ref="6"/><tag k="highway" v="residential"/>
                  </way>
                  <way id="104">
                    <nd ref="3"/><nd ref="7"/><tag k="highway" v="secondary"/>
                  </way>
                  <way id="105">
                    <nd ref="1"/><nd ref="8"/><nd ref="7"/>
                    <tag k="highway" v="residential"/><tag k="maxspeed" v="15"/>
                  </way>
                  <relation id="201">
                    <member type="way" ref="101" role="from"/>
                    <member type="node" ref="3" role="via"/>
                    <member type="way" ref="104" role="to"/>
                    <tag k="type" v="restriction"/><tag k="restriction" v="no_right_turn"/>
                  </relation>
                </osm>
                """);
        var settings = new RouteConfig.Search(20, 30, 10000, 5000, 5000, 2, Map.of(Mode.ROAD, 2.0), null, null, null, null);
        var osm = new RouteConfig.GraphHopper(input.toString(), directory.resolve("cache").toString(), "RAM_STORE",
                0, false, null, null, 0.65, 0.45, 0.18, 0.01, Map.of(), 40, null, null);
        config = new RouteConfig(null, null, settings, osm);
        graph = new RoadGraph(config);
        places = new RoadPlaces(config, graph, JSON);
        planner = new OsmRoadPlanner(graph, places, config);
    }

    @AfterAll
    static void close() { if (graph != null) graph.close(); }

    @Test
    void mixedPlannerUsesRoadFromAnAirportWhenLastLegRequiresRoad() throws Exception {
        var file = new org.springframework.core.io.ByteArrayResource("""
                {"type":"node","id":"airport-a","mode":"AIR","name":"A","lon":120.01,"lat":30.01}
                {"type":"node","id":"airport-b","mode":"AIR","name":"B","lon":120.02,"lat":30}
                {"type":"edge","id":"flight","mode":"AIR","from":"airport-a","to":"airport-b","km":1.5,"minutes":0.01,"bidirectional":true}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var transit = NetworkLoader.load("TEST", java.util.List.of(new NetworkLoader.Source(file, null, false)), JSON);
        var network = new RoutePlanner(transit, config);
        var water = new WaterRoutePlanner(network, transit, new WaterGeometry(null, null, JSON), config);
        var mixed = new MixedRoutePlanner(transit, places, network, planner, water, config);
        var route = mixed.plan(JSON.readValue("""
                {"modes":["ROAD","AIR"],"legModes":["AIR","ROAD"],
                 "stops":[{"lon":120,"lat":30,"modes":["ROAD"]},
                          {"lon":120.01,"lat":30.01,"modes":["AIR"]},
                          {"lon":120.02,"lat":30,"modes":["ROAD"]}]}
                """, Request.class)).routes().getFirst();
        assertThat(route.segments().stream().filter(s -> s.leg() == 1).map(Segment::mode)).contains(Mode.AIR);
        assertThat(route.segments().stream().filter(s -> s.leg() == 2).map(Segment::mode))
                .contains(Mode.ROAD).doesNotContain(Mode.AIR);
        assertThat(route.stops()).extracting(SnappedStop::mode).containsExactly(Mode.ROAD, Mode.AIR, Mode.ROAD);
    }

    @Test
    void mixedPlannerSkipsRoadAlternativesWhenFasterDiverseFlightsFillTheRequest() throws Exception {
        var file = new org.springframework.core.io.ByteArrayResource("""
                {"type":"node","id":"a","mode":"AIR","name":"A","lon":120,"lat":30}
                {"type":"node","id":"b","mode":"AIR","name":"B","lon":120.02,"lat":30}
                {"type":"node","id":"c","mode":"AIR","name":"C","lon":120.01,"lat":30.01}
                {"type":"edge","id":"ab","mode":"AIR","from":"a","to":"b","km":2,"minutes":0.01}
                {"type":"edge","id":"ac","mode":"AIR","from":"a","to":"c","km":2,"minutes":0.006}
                {"type":"edge","id":"cb","mode":"AIR","from":"c","to":"b","km":2,"minutes":0.006}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var transit = NetworkLoader.load("TEST", java.util.List.of(new NetworkLoader.Source(file, null, false)), JSON);
        var network = new RoutePlanner(transit, config);
        var water = new WaterRoutePlanner(network, transit, new WaterGeometry(null, null, JSON), config);
        var mixed = new MixedRoutePlanner(transit, places, network, planner, water, config);
        String request = """
                {"modes":[%s],"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}],
                 "snapRadiusKm":{"AIR":0.001},"constraints":{"maxTransfers":0},"alternatives":%d}
                """;
        var flights = network.plan(JSON.readValue(request.formatted("\"AIR\"", 2), Request.class));
        var road = planner.plan(JSON.readValue(request.formatted("\"ROAD\"", 1), Request.class));
        var result = mixed.plan(JSON.readValue(request.formatted("\"ROAD\",\"AIR\"", 2), Request.class));
        assertThat(result.routes()).hasSize(2).allSatisfy(route ->
                assertThat(route.segments()).extracting(Segment::mode).containsOnly(Mode.AIR));
        assertThat(result.visitedStates()).isEqualTo(flights.visitedStates() + road.visitedStates());
    }

    @Test
    void identifiesNamedRoadAndDistanceWithinLookupRadius() {
        var match = graph.nearestNamedRoad(new Position(120.015, 30.0005), 0.25);
        assertThat(match).isNotNull();
        assertThat(match.name()).isEqualTo("测试大道");
        assertThat(match.ref()).isEqualTo("G101");
        assertThat(match.distanceKm()).isBetween(0.05, 0.06);
        assertThat(graph.nearestNamedRoad(new Position(120.015, 30.0005), 0.02)).isNull();
    }

    @Test
    void routesOnOsmAndHonorsOnewayAndVehicleHeight() {
        var direct = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}]}
                """);
        var reverse = plan("""
                {"stops":[{"lon":120.02,"lat":30},{"lon":120,"lat":30}]}
                """);
        var tall = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}],"constraints":{"heightM":4}}
                """);
        assertThat(direct.metrics().km()).isBetween(1.8, 2.0);
        assertThat(reverse.metrics().km()).isGreaterThan(3.4);
        assertThat(tall.metrics().km()).isCloseTo(reverse.metrics().km(), within(0.001));
        assertThat(direct.metrics().price()).isCloseTo(direct.metrics().km() * 1.10, within(0.002));
        assertThat(tall.metrics().price()).isCloseTo(tall.metrics().km() * 0.65, within(0.002));
    }

    @Test
    void reportsBridgeLimitsAndRoutesAroundBridgesWhenRequested() {
        var direct = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}]}
                """);
        assertThat(direct.segments().getFirst().features()).singleElement().satisfies(feature -> {
            assertThat(feature.kind()).isEqualTo("BRIDGE");
            assertThat(feature.heightM()).isEqualTo(3.5);
            assertThat(feature.weightT()).isNull();
        });
        var detour = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}],"constraints":{"avoidBridges":true}}
                """);
        var strict = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}],
                 "constraints":{"weightT":8,"requireKnownLimits":true}}
                """);
        assertThat(detour.metrics().km()).isGreaterThan(direct.metrics().km());
        assertThat(strict.metrics().km()).isCloseTo(detour.metrics().km(), within(0.001));
        assertThat(detour.segments().getFirst().features()).isEmpty();
    }

    @Test
    void returnsOrderedLegsAndDetoursAroundCrossedPolygon() {
        var via = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.01,"lat":30.01},{"lon":120.02,"lat":30}],
                 "avoidAreas":[{"policy":"BLOCK","rings":[[[120.009,29.999],[120.011,29.999],[120.011,30.001],[120.009,30.001]]]}]}
                """);
        assertThat(via.stops()).hasSize(3);
        assertThat(via.segments()).extracting(Segment::leg).containsExactly(1, 2);
        assertThat(via.segments().stream().flatMap(leg -> leg.geometry().stream()).mapToDouble(Position::lat).max().orElseThrow())
                .isCloseTo(30.01, within(1e-6));
        assertThat(via.metrics().km()).isGreaterThan(3.4);
        assertThat(via.metrics().carbonKg()).isCloseTo(via.metrics().km() * 0.18, within(0.002));
    }

    @Test
    void rejectsStopInsideHardArea() {
        assertThatThrownBy(() -> plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}],
                 "avoidAreas":[{"rings":[[[119.999,29.999],[120.001,29.999],[120.001,30.001],[119.999,30.001]]]}]}
                """)).isInstanceOfSatisfying(RouteException.class, e -> assertThat(e.code).isEqualTo("SNAP_FAILED"));
    }

    @Test
    void keepsOsmTurnRestrictionsWhenUsingRequestWeights() {
        var route = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":29.99}],
                 "objective":"CUSTOM","weights":{"minutes":1}}
                """);
        assertThat(route.segments().getFirst().geometry()).anyMatch(point -> point.lat() > 30.005);
    }

    @Test
    void softAreaPenaltyCanChangeTheRoute() {
        var penalized = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}],
                 "avoidAreas":[{"policy":"PENALIZE","penalty":20,
                 "rings":[[[120.009,29.999],[120.011,29.999],[120.011,30.001],[120.009,30.001]]]}]}
                """);
        assertThat(penalized.metrics().km()).isGreaterThan(3.4);
    }

    @Test
    void keepsRepeatedWaypointsInOrder() {
        var repeated = plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":120,"lat":30},{"lon":120.02,"lat":30}]}
                """);
        assertThat(repeated.stops()).hasSize(3);
        assertThat(repeated.segments()).extracting(Segment::leg).containsExactly(1, 2);
        assertThat(repeated.segments().getFirst().metrics().km()).isZero();
        assertThat(repeated.segments().getLast().metrics().km()).isBetween(1.8, 2.0);
    }

    @Test
    void identifiesTheOutOfBoundsStop() {
        assertThatThrownBy(() -> plan("""
                {"stops":[{"lon":120,"lat":30},{"lon":121,"lat":31}]}
                """)).isInstanceOfSatisfying(RouteException.class, e -> {
            assertThat(e.code).isEqualTo("SNAP_FAILED");
            assertThat(e.getMessage()).contains("终点", "121.00000, 31.00000", "超出");
        });
    }

    private Route plan(String input) {
        var result = planner.plan(JSON.readValue(input, Request.class));
        assertThat(result.dataset()).isEqualTo("OSM");
        return result.routes().getFirst();
    }

    @Test
    void distinguishesVisitedStateLimitFromDeadline() {
        var request = JSON.readValue("""
                {"stops":[{"lon":120,"lat":30},{"lon":120.02,"lat":30}]}
                """, Request.class);
        assertThatThrownBy(() -> planner.plan(request, System.nanoTime() + 5_000_000_000L, 1))
                .isInstanceOfSatisfying(RouteException.class, e -> {
                    assertThat(e.code).isEqualTo("SEARCH_LIMIT");
                    assertThat(e.getMessage()).contains("访问状态");
                });
        assertThatThrownBy(() -> planner.plan(request, System.nanoTime() - 1, 5000))
                .isInstanceOfSatisfying(RouteException.class, e -> {
                    assertThat(e.code).isEqualTo("SEARCH_LIMIT");
                    assertThat(e.getMessage()).contains("时间上限");
                });
    }
}
