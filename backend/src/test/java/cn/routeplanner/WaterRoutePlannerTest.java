package cn.routeplanner;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.locationtech.jts.geom.Geometry;
import org.springframework.core.io.ByteArrayResource;
import tools.jackson.databind.json.JsonMapper;

import static cn.routeplanner.RoutingModel.*;
import static org.assertj.core.api.Assertions.*;

class WaterRoutePlannerTest {
    @TempDir Path directory;
    private final JsonMapper mapper = JsonMapper.builder().build();
    private WaterGeometry water;
    private WaterRoutePlanner planner;

    @BeforeEach
    void loadSeaWithIsland() throws Exception {
        Path file = directory.resolve("ocean.ndjson");
        Files.writeString(file, """
                {"bounds":[120,30,121,31],"km2":10000,"geometry":{"type":"Polygon","coordinates":[[[120,30],[121,30],[121,31],[120,31],[120,30]],[[120.4,30.4],[120.4,30.6],[120.6,30.6],[120.6,30.4],[120.4,30.4]]]}}
                """);
        useOcean(file);
    }

    private void useOcean(Path file) throws Exception {
        useOcean(file, new NetworkGraph("EMPTY", Map.of(), List.of()));
    }

    private void useOcean(Path file, NetworkGraph graph) throws Exception {
        water = new WaterGeometry(null, file.toString(), mapper);
        var search = new RouteConfig.Search(10, 10, 1000, 100000, 10000, 1, Map.of(Mode.WATER, 3.0),
                null, null, null, true);
        var config = new RouteConfig(null, null, search, null,
                new RouteConfig.OpenWater(file.toString(), .025, 1.0, 10.0, 25.0, .35, .085, .015));
        planner = new WaterRoutePlanner(new RoutePlanner(graph, config), graph, water, config);
    }

    @Test
    void connectsUnchartedSeaPointsAndDetoursAroundIsland() throws Exception {
        var route = plan("""
                {"modes":["WATER"],"stops":[{"lon":120.2,"lat":30.5},{"lon":120.8,"lat":30.5}]}
                """).routes().getFirst();
        var shape = Geo.line(route.segments().getFirst().geometry());
        Geometry island = Geo.FACTORY.toGeometry(new org.locationtech.jts.geom.Envelope(120.4, 120.6, 30.4, 30.6));
        assertThat(shape.intersection(island).getLength()).isZero();
        assertThat(route.metrics().km()).isGreaterThan(Geo.km(new Position(120.2,30.5), new Position(120.8,30.5)));
        assertInWater(route);
    }

    @Test
    void honorsWaypointsAndHardAvoidanceAcrossTheDirectLine() throws Exception {
        var route = plan("""
                {"modes":["WATER"],"stops":[{"lon":120.1,"lat":30.2},{"lon":120.5,"lat":30.2},{"lon":120.9,"lat":30.2}],
                 "avoidAreas":[{"policy":"BLOCK","modes":["WATER"],"rings":[[[120.28,30.1],[120.35,30.1],[120.35,30.3],[120.28,30.3]]]}]}
                """).routes().getFirst();
        assertThat(route.stops()).hasSize(3);
        assertThat(route.segments()).extracting(Segment::leg).containsExactly(1,2);
        Geometry blocked = Geo.FACTORY.toGeometry(new org.locationtech.jts.geom.Envelope(120.28,120.35,30.1,30.3));
        assertThat(route.segments().stream().anyMatch(segment -> Geo.line(segment.geometry()).intersects(blocked))).isFalse();
        assertInWater(route);
    }

    @Test
    void snapsNearbyShoreAndKeepsOriginalRequestCoordinates() throws Exception {
        var route = plan("""
                {"modes":["WATER"],"stops":[{"lon":119.995,"lat":30.2},{"lon":120.3,"lat":30.2}]}
                """).routes().getFirst();
        assertThat(route.stops().getFirst().requested().lon()).isEqualTo(119.995);
        assertThat(route.stops().getFirst().snapped().lon()).isEqualTo(120);
        assertThat(route.stops().getFirst().snapKm()).isGreaterThan(.4);
        assertInWater(route);
    }

    @Test
    void rejectsDistantLandAndMissingDepthWhenRequired() {
        assertThatThrownBy(() -> plan("""
                {"modes":["WATER"],"stops":[{"lon":112,"lat":37},{"lon":120.2,"lat":30.2}]}
                """)).isInstanceOf(RouteException.class);
        assertThatThrownBy(() -> plan("""
                {"modes":["WATER"],"stops":[{"lon":120.1,"lat":30.2},{"lon":120.3,"lat":30.2}],
                 "constraints":{"draftM":5,"requireKnownLimits":true}}
                """)).isInstanceOf(RouteException.class);
    }

    @Test
    void refinesLocallyToTraverseFiftyMetreChannelOnALongJourney() throws Exception {
        Path file = directory.resolve("channel.ndjson");
        Files.writeString(file, """
                {"bounds":[120,30,120.6,30.4],"km2":2000,"geometry":{"type":"Polygon","coordinates":[[[120,30],[120.2,30],[120.2,30.20053],[120.4,30.20053],[120.4,30],[120.6,30],[120.6,30.4],[120.4,30.4],[120.4,30.20103],[120.2,30.20103],[120.2,30.4],[120,30.4],[120,30]]]}}
                """);
        useOcean(file);
        var result = plan("""
                {"modes":["WATER"],"stops":[{"lon":120.05,"lat":30.15},{"lon":120.55,"lat":30.15}]}
                """);
        assertThat(result.visitedStates()).isLessThan(50000);
        assertInWater(result.routes().getFirst());
    }

    @Test
    void choosesConnectedRiverInsteadOfNearerIsolatedWaterAndKeepsPointsAlreadyInWater() throws Exception {
        Path file = directory.resolve("river-and-pond.ndjson");
        Files.writeString(file, """
                {"bounds":[120,30,121,31],"geometry":{"type":"Polygon","coordinates":[[[120,30],[121,30],[121,31],[120,31],[120,30]]]}}
                {"bounds":[119.99,30.2,119.995,30.205],"geometry":{"type":"Polygon","coordinates":[[[119.99,30.2],[119.995,30.2],[119.995,30.205],[119.99,30.205],[119.99,30.2]]]}}
                """);
        useOcean(file);
        var route = plan("""
                {"modes":["WATER"],"stops":[{"lon":119.994,"lat":30.21},{"lon":120.1,"lat":30.21}]}
                """).routes().getFirst();
        assertThat(route.stops().getFirst().snapped().lon()).isEqualTo(120);
        assertInWater(route);
        assertThatThrownBy(() -> plan("""
                {"modes":["WATER"],"stops":[{"lon":119.993,"lat":30.202},{"lon":120.1,"lat":30.21}]}
                """)).isInstanceOfSatisfying(RouteException.class, e -> assertThat(e.code).isEqualTo("NO_ROUTE"));
    }

    @Test
    void keepsRoundedShoreProjectionInsideTheActualWaterPolygon() throws Exception {
        Path file = directory.resolve("angled-shore.ndjson");
        Files.writeString(file, """
                {"bounds":[121.4691486,31.18218685,121.47076747290937,31.1837117],"geometry":{"type":"Polygon","coordinates":[[[121.4691486,31.1837117],[121.4694193,31.183364],[121.47076747290937,31.18218685],[121.4691486,31.1837117]]]}}
                """);
        useOcean(file);
        var surface = water.surface(new org.locationtech.jts.geom.Envelope(121,122,31,32));
        var point = new Position(121.468024,31.182539);
        var snapped = surface.nearest(point, 1);
        assertThat(snapped).isNotNull();
        assertThat(surface.covers(snapped)).isTrue();
        assertThat(Geo.km(point, snapped)).isLessThan(.2);
    }

    @Test
    void rejectsPointOnlyWaterConnectionsWithoutExhaustingTheGrid() throws Exception {
        Path file = directory.resolve("touch.ndjson");
        Files.writeString(file, """
                {"bounds":[120,30,120.1,30.1],"geometry":{"type":"Polygon","coordinates":[[[120,30],[120.1,30],[120.1,30.1],[120,30.1],[120,30]]]}}
                {"bounds":[120.1,30.1,120.2,30.2],"geometry":{"type":"Polygon","coordinates":[[[120.1,30.1],[120.2,30.1],[120.2,30.2],[120.1,30.2],[120.1,30.1]]]}}
                """);
        useOcean(file);
        assertThatThrownBy(() -> plan("""
                {"modes":["WATER"],"stops":[{"lon":120.05,"lat":30.05},{"lon":120.15,"lat":30.15}]}
                """)).isInstanceOfSatisfying(RouteException.class, e -> assertThat(e.code).isEqualTo("NO_ROUTE"));
    }

    @Test
    void joinsWaterTilesWithoutCrossingSmallIslandsOrDryGaps() throws Exception {
        Path file = directory.resolve("tiles.ndjson");
        Files.writeString(file, """
                {"bounds":[120,30,120.5,31],"geometry":{"type":"Polygon","coordinates":[[[120,30],[120.5,30],[120.5,31],[120,31],[120,30]],[[120.3,30.4998],[120.3002,30.4998],[120.3002,30.5002],[120.3,30.5002],[120.3,30.4998]]]}}
                {"bounds":[120.5,30,121,31],"geometry":{"type":"Polygon","coordinates":[[[120.5,30],[121,30],[121,31],[120.5,31],[120.5,30]]]}}
                """);
        useOcean(file);
        var surface = water.surface(new org.locationtech.jts.geom.Envelope(120,121,30,31));
        assertThat(surface.covers(new Position(120.4,30.5), new Position(120.6,30.5))).isTrue();
        assertThat(surface.covers(new Position(120.2,30.5), new Position(120.6,30.5))).isFalse();
        var route = plan("""
                {"modes":["WATER"],"stops":[{"lon":120.2,"lat":30.5},{"lon":120.6,"lat":30.5}]}
                """).routes().getFirst();
        assertInWater(route);
    }

    @Test
    void returnsValidatedRouteWhenItsGridUsesExactlyTheStateBudget() throws Exception {
        var request = mapper.readValue("""
                {"modes":["WATER"],"stops":[{"lon":120.2,"lat":30.5},{"lon":120.8,"lat":30.5}],
                 "avoidAreas":[{"policy":"PENALIZE","penalty":1,"rings":[[[120.1,30.1],[120.9,30.1],[120.9,30.9],[120.1,30.9]]]}]}
                """, Request.class);
        var expected = planner.plan(request);
        var result = planner.plan(request, Long.MAX_VALUE, expected.visitedStates());
        var route = result.routes().getFirst();
        assertThat(result.visitedStates()).isEqualTo(expected.visitedStates());
        assertThat(route.segments().getFirst().geometry()).hasSizeGreaterThan(2);
        assertThat(route.score()).isCloseTo(expected.routes().getFirst().score(), within(1e-9));
        assertThat(route.score()).isGreaterThan(route.metrics().minutes());
        assertInWater(route);
    }

    @Test
    void prefersTheSameMarkedWaterwayForStationIdsAndTheirCoordinates() throws Exception {
        var fixture = new ByteArrayResource("""
                {"type":"node","id":"west","name":"West dock","lon":120.1,"lat":30.2,"mode":"WATER"}
                {"type":"node","id":"east","name":"East dock","lon":120.3,"lat":30.2,"mode":"WATER"}
                {"type":"edge","id":"ferry","from":"west","to":"east","mode":"WATER","km":30,"minutes":20,"tags":["FERRY"],"geometry":[[120.1,30.2],[120.2,30.3],[120.3,30.2]]}
                """.getBytes(StandardCharsets.UTF_8));
        var graph = NetworkLoader.load("TEST", List.of(new NetworkLoader.Source(fixture, null, false)), mapper);
        useOcean(directory.resolve("ocean.ndjson"), graph);
        var byName = plan("""
                {"modes":["WATER"],"stops":[{"nodeId":"west"},{"nodeId":"east"}]}
                """).routes().getFirst();
        var byPoint = plan("""
                {"modes":["WATER"],"stops":[{"lon":120.1,"lat":30.2},{"lon":120.3,"lat":30.2}]}
                """).routes().getFirst();
        assertThat(byPoint.segments()).isEqualTo(byName.segments());
        assertThat(byPoint.segments().getFirst().edgeIds()).containsExactly("ferry");

        var offNetwork = plan("""
                {"modes":["WATER"],"stops":[{"lon":120.104,"lat":30.2},{"lon":120.3,"lat":30.2}]}
                """).routes().getFirst();
        assertThat(offNetwork.segments().getFirst().features()).extracting(RouteFeature::kind).containsOnly("WATER_AREA");
    }

    @Test
    void surfaceInferenceDoesNotSatisfyRequiredNavigabilityTags() {
        assertThatThrownBy(() -> plan("""
                {"modes":["WATER"],"stops":[{"lon":120.1,"lat":30.2},{"lon":120.3,"lat":30.2}],
                 "constraints":{"requiredTags":["NAVIGABLE_WATER"]}}
                """)).isInstanceOfSatisfying(RouteException.class, e -> assertThat(e.code).isEqualTo("NO_ROUTE"));
    }

    private Result plan(String json) throws Exception { return planner.plan(mapper.readValue(json, Request.class)); }

    private void assertInWater(Route route) {
        var surface = water.surface(new org.locationtech.jts.geom.Envelope(119,122,29,32));
        for (var segment : route.segments()) {
            var points = segment.geometry();
            for (int i = 1; i < points.size(); i++) {
                assertThat(surface.covers(points.get(i - 1), points.get(i))).isTrue();
            }
        }
    }
}
