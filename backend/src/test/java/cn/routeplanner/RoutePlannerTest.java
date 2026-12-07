package cn.routeplanner;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.ObjectMapper;

import static cn.routeplanner.RoutingModel.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
class RoutePlannerTest {
    @Autowired RoutePlanner planner;
    @Autowired ObjectMapper json;

    @ParameterizedTest
    @CsvSource({"ROAD,rd-sh,rd-nj,rd-wh", "RAIL,rl-sh,rl-nj,rl-bj",
            "AIR,ar-sh,ar-wh,ar-cd", "WATER,wt-sh,wt-wh,wt-cq"})
    void plansEachModeWithOrderedWaypoint(Mode mode, String from, String via, String to) {
        var result = plan("""
                {"stops":[{"nodeId":"%s"},{"nodeId":"%s"},{"nodeId":"%s"}],"modes":["%s"]}
                """.formatted(from, via, to, mode));
        var route = result.routes().get(0);
        assertThat(result.dataset()).isEqualTo("DEMO");
        assertThat(route.stops()).extracting(SnappedStop::nodeId).containsExactly(from, via, to);
        assertThat(route.segments()).extracting(Segment::mode).containsOnly(mode);
        assertThat(route.segments()).extracting(Segment::leg).containsExactly(1, 2);
        assertThat(route.metrics().km()).isPositive();
    }

    @Test
    void waterRoutesUseMarkedEdgesWithoutInferredShoreLinks() throws Exception {
        var file = new org.springframework.core.io.ByteArrayResource("""
                {"type":"node","id":"pier","name":"Dock","lon":120,"lat":30,"mode":"WATER"}
                {"type":"node","id":"berth","lon":120,"lat":30,"mode":"WATER"}
                {"type":"node","id":"destination","lon":120.02,"lat":30,"mode":"WATER"}
                {"type":"node","id":"land","name":"Land","lon":120,"lat":31,"mode":"WATER"}
                {"type":"edge","id":"dock","from":"pier","to":"berth","mode":"WATER","bidirectional":true,"km":0,"minutes":0,"tags":["WATER_DOCK","STATION_LINK"]}
                {"type":"edge","id":"ferry","from":"berth","to":"destination","mode":"WATER","km":2,"minutes":5,"tags":["FERRY"]}
                {"type":"edge","id":"unmarked","from":"berth","to":"destination","mode":"WATER","km":2,"minutes":1,"tags":["NAVIGABILITY_UNKNOWN"]}
                {"type":"edge","id":"shore","from":"land","to":"berth","mode":"WATER","km":111,"minutes":1,"tags":["STATION_LINK"]}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var graph = NetworkLoader.load("TEST", List.of(new NetworkLoader.Source(file, null, false)), json);
        var settings = new RouteConfig.Search(10, 5, 100, 1000, 1000, 1,
                java.util.Map.of(Mode.WATER, 1.0), null, null, null, true);
        var water = new RoutePlanner(graph, new RouteConfig(null, null, settings, null));
        var marked = water.plan(json.readValue("""
                {"modes":["WATER"],"stops":[{"nodeId":"pier"},{"nodeId":"destination"}]}
                """, Request.class)).routes().getFirst();
        assertThat(marked.segments().getFirst().edgeIds()).containsExactly("ferry");
        assertThat(marked.metrics().minutes()).isEqualTo(5);
        assertThatThrownBy(() -> water.plan(json.readValue("""
                {"modes":["WATER"],"stops":[{"nodeId":"land"},{"nodeId":"destination"}]}
                """, Request.class))).isInstanceOf(RouteException.class);
    }

    @Test
    void blocksSegmentsThatCrossAPolygonWithBothEdgeEndpointsOutside() {
        var result = plan("""
                {"stops":[{"nodeId":"rd-nj"},{"nodeId":"rd-hf"}],"modes":["ROAD"],
                 "avoidAreas":[{"policy":"BLOCK","rings":[[[117.7,31.7],[118.1,31.7],[118.1,32.3],[117.7,32.3]]]}]}
                """);
        assertThat(result.routes().get(0).segments().get(0).edgeIds()).doesNotContain("rd-nj-hf");
    }

    @Test
    void penalizesAnEdgeWithoutChangingReportedDistanceOrDuration() {
        var result = plan("""
                {"stops":[{"nodeId":"rd-nj"},{"nodeId":"rd-hf"}],"modes":["ROAD"],
                 "avoidAreas":[{"policy":"PENALIZE","penalty":40,"rings":[[[117.7,31.7],[118.1,31.7],[118.1,32.3],[117.7,32.3]]]}]}
                """);
        var route = result.routes().get(0);
        assertThat(route.metrics().km()).isEqualTo(177);
        assertThat(route.score()).isEqualTo(route.metrics().minutes() + 40);
    }

    @Test
    void supportsPolygonHoles() {
        var result = plan("""
                {"stops":[{"nodeId":"rd-nj"},{"nodeId":"rd-hf"}],"modes":["ROAD"],
                 "avoidAreas":[{"rings":[[[116,30],[120,30],[120,34],[116,34]],[[117,31],[119,31],[119,33],[117,33]]]}]}
                """);
        assertThat(result.routes().get(0).segments().get(0).edgeIds()).containsExactly("rd-nj-hf");
    }

    @Test
    void rejectsSelfCrossingPolygonAndBlockedStop() {
        assertThatThrownBy(() -> plan("""
                {"stops":[{"nodeId":"rd-nj"},{"nodeId":"rd-hf"}],
                 "avoidAreas":[{"rings":[[[117,30],[119,33],[119,30],[117,33]]]}]}
                """)).isInstanceOf(RouteException.class).hasMessageContaining("多边形无效");
        assertThatThrownBy(() -> plan("""
                {"stops":[{"nodeId":"rd-nj"},{"nodeId":"rd-hf"}],
                 "avoidAreas":[{"rings":[[[118,31],[119,31],[119,33],[118,33]]]}]}
                """)).isInstanceOfSatisfying(RouteException.class, e -> assertThat(e.code).isEqualTo("SNAP_FAILED"));
    }

    @Test
    void onlyTransfersThroughLinksAndHonorsGlobalTransferCount() {
        String body = """
                {"stops":[{"nodeId":"rd-sh"},{"nodeId":"rl-nj"},{"nodeId":"ar-cq"}],
                 "modes":["ROAD","RAIL","AIR"],"constraints":{"maxTransfers":%d}}
                """;
        var route = plan(body.formatted(3)).routes().get(0);
        assertThat(route.transfers()).isEqualTo(3);
        assertThat(route.segments()).extracting(Segment::mode).contains(Mode.TRANSFER, Mode.AIR);
        assertThatThrownBy(() -> plan(body.formatted(2)))
                .isInstanceOfSatisfying(RouteException.class, e -> assertThat(e.code).isEqualTo("NO_ROUTE"));
    }

    @Test
    void enforcesRoadOnLastLegEvenWhenAirWouldBeFaster() {
        var route = plan("""
                {"stops":[{"nodeId":"rd-sh"},{"nodeId":"ar-wh"},{"nodeId":"rd-gz"}],
                 "modes":["ROAD","AIR"],"legModes":["AIR","ROAD"]}
                """).routes().getFirst();
        assertThat(route.segments().stream().filter(s -> s.leg() == 1).map(Segment::mode)).contains(Mode.AIR);
        assertThat(route.segments().stream().filter(s -> s.leg() == 2).map(Segment::mode))
                .contains(Mode.ROAD).doesNotContain(Mode.AIR);
        assertThatThrownBy(() -> plan("""
                {"stops":[{"nodeId":"rd-sh"},{"nodeId":"rd-gz"}],"modes":["ROAD"],"legModes":["AIR"]}
                """)).isInstanceOf(RouteException.class).hasMessageContaining("每程交通方式");
    }

    @Test
    void filtersVehicleLimitsAndTollRoads() {
        var overheight = plan("""
                {"stops":[{"nodeId":"rd-nj"},{"nodeId":"rd-hf"}],"constraints":{"heightM":5}}
                """).routes().get(0);
        assertThat(overheight.segments().get(0).edgeIds()).doesNotContain("rd-nj-hf");
        var tollFree = plan("""
                {"stops":[{"nodeId":"rd-sh"},{"nodeId":"rd-wh"}],"constraints":{"avoidTolls":true}}
                """).routes().get(0);
        assertThat(tollFree.segments().get(0).edgeIds()).contains("rd-sh-hz").doesNotContain("rd-sh-nj");
    }

    @Test
    void snapsCoordinatesAndFindsDistinctAlternatives() {
        var result = plan("""
                {"stops":[{"lon":121.475,"lat":31.2304},{"nodeId":"rd-nj"},{"nodeId":"rd-wh"}],
                 "alternatives":2,"snapRadiusKm":{"ROAD":2}}
                """);
        assertThat(result.routes()).hasSize(2);
        assertThat(result.routes().get(0).stops().get(0).nodeId()).isEqualTo("rd-sh");
        assertThat(result.routes().get(0).stops().get(0).snapKm()).isPositive();
        assertThat(result.routes().get(0).segments()).isNotEqualTo(result.routes().get(1).segments());
    }

    @Test
    void adjustsTimeAndAllowsCustomObjectives() {
        var route = plan("""
                {"stops":[{"nodeId":"rd-sh"},{"nodeId":"rd-nj"}],"objective":"CUSTOM","weights":{"minutes":2},
                 "preferences":{"timeMultipliers":{"ROAD":1.25},"modeMultipliers":{"ROAD":0.5}}}
                """).routes().get(0);
        assertThat(route.metrics().minutes()).isEqualTo(251.25);
        assertThat(route.score()).isEqualTo(251.25);
    }

    private Result plan(String body) {
        return planner.plan(json.readValue(body, Request.class));
    }
}
