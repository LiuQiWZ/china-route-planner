package cn.routeplanner;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;
import org.locationtech.jts.geom.Envelope;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static cn.routeplanner.NetworkGraph.*;
import static cn.routeplanner.RoutingModel.*;

@Configuration(proxyBeanMethods = false)
class NetworkLoader {
    private static final int MAX_LINE_LENGTH = 2_000_000;

    record Source(Resource resource, Mode mode, boolean gzip) {}
    record NodeRow(String type, String id, String name, Mode mode, Double lon, Double lat) {}
    record EdgeRow(String type, String id, String from, String to, Mode mode, Boolean bidirectional,
                   String edgeClass, String operator, Set<String> tags, Limits limits, Boolean closed,
                   Double km, Double minutes, Double price, Double carbonKg, Double risk,
                   List<List<Double>> geometry) {}

    @Bean
    NetworkGraph networkGraph(RouteConfig config, ObjectMapper mapper) throws IOException {
        List<Source> sources = new ArrayList<>();
        var network = config.network();
        addSource(sources, network.road(), Mode.ROAD);
        addSource(sources, network.rail(), Mode.RAIL);
        addSource(sources, network.air(), Mode.AIR);
        addSource(sources, network.water(), Mode.WATER);
        addSource(sources, network.transfers(), Mode.TRANSFER);
        if (!sources.isEmpty()) return load("CONFIGURED", sources, mapper);
        String pbf = config.graphhopper() == null ? null : config.graphhopper().osmPath();
        if (network.demoWhenEmpty() && (pbf == null || pbf.isBlank())) {
            return load("DEMO", List.of(new Source(new ClassPathResource("demo-network.ndjson"), null, false)), mapper);
        }
        return load("EMPTY", List.of(), mapper);
    }

    private static void addSource(List<Source> sources, String path, Mode mode) throws IOException {
        if (path == null || path.isBlank()) return;
        Path location = Path.of(path);
        if (Files.isDirectory(location)) {
            try (var children = Files.list(location)) {
                var files = children.filter(Files::isRegularFile).filter(NetworkLoader::isShard).sorted().toList();
                if (files.isEmpty()) throw new IOException("路网分片目录为空: " + location.toAbsolutePath());
                for (Path file : files) addFile(sources, mode, file);
            }
        } else {
            addFile(sources, mode, location);
        }
    }

    private static boolean isShard(Path file) {
        String name = file.getFileName().toString();
        return name.endsWith(".ndjson") || name.endsWith(".ndjson.gz");
    }

    private static void addFile(List<Source> sources, Mode mode, Path file) throws IOException {
        if (!Files.isRegularFile(file) || !Files.isReadable(file)) {
            throw new IOException("路网文件无法读取: " + file.toAbsolutePath());
        }
        sources.add(new Source(new FileSystemResource(file), mode, file.toString().endsWith(".gz")));
    }

    static NetworkGraph load(String dataset, List<Source> sources, ObjectMapper mapper) throws IOException {
        var nodes = new HashMap<String, Node>();
        var edges = new ArrayList<Edge>();
        var ids = new HashSet<String>();
        var nodeReader = mapper.readerFor(NodeRow.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        var edgeReader = mapper.readerFor(EdgeRow.class).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

        for (Source source : sources) {
            read(source, mapper, "node", json -> {
                NodeRow row = nodeReader.readValue(json);
                addNode(nodes, row, source.mode);
            });
        }
        for (Source source : sources) {
            read(source, mapper, "edge", json -> {
                EdgeRow row = edgeReader.readValue(json);
                addEdge(edges, ids, nodes, row, source.mode);
            });
        }
        return new NetworkGraph(dataset, nodes, edges);
    }

    private static void read(Source source, ObjectMapper mapper, String expected, Consumer<JsonNode> consumer)
            throws IOException {
        try (var input = source.resource.getInputStream();
             var decoded = source.gzip ? new GZIPInputStream(input) : input;
             var reader = new BufferedReader(new InputStreamReader(decoded, StandardCharsets.UTF_8))) {
            String line;
            long lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (lineNumber == 1 && line.startsWith("\ufeff")) line = line.substring(1);
                if (line.isBlank()) continue;
                try {
                    require(line.length() <= MAX_LINE_LENGTH, "单行数据超过长度上限");
                    JsonNode json = mapper.readTree(line);
                    String type = json.path("type").asString("");
                    require(type.equals("node") || type.equals("edge"), "type 必须为 node 或 edge");
                    if (type.equals(expected)) consumer.accept(json);
                } catch (RuntimeException ex) {
                    throw new IOException(source.resource.getDescription() + ":" + lineNumber + " " + ex.getMessage(), ex);
                }
            }
        }
    }

    private static void addNode(Map<String, Node> nodes, NodeRow row, Mode sourceMode) {
        checkId(row.id, "节点 ID");
        require(row.mode != null && row.mode != Mode.TRANSFER, "节点必须属于四种交通方式之一");
        require(sourceMode == null || sourceMode == row.mode, "节点交通方式与配置文件槽位不符");
        var node = new Node(nodes.size(), row.id, row.name == null ? "" : row.name.strip(), row.mode,
                point(row.lon, row.lat));
        require(nodes.putIfAbsent(row.id, node) == null, "重复节点 ID: " + row.id);
    }

    private static void addEdge(List<Edge> edges, Set<String> ids, Map<String, Node> nodes, EdgeRow row, Mode sourceMode) {
        checkId(row.id, "边 ID");
        require(!row.id.endsWith("~reverse"), "边 ID 后缀 ~reverse 保留给自动生成的反向边");
        require(ids.add(row.id), "重复边 ID: " + row.id);
        boolean bidirectional = Boolean.TRUE.equals(row.bidirectional);
        String reverseId = row.id + "~reverse";
        require(!bidirectional || ids.add(reverseId), "重复反向边 ID: " + reverseId);
        Node from = nodes.get(row.from);
        Node to = nodes.get(row.to);
        require(from != null && to != null && !from.equals(to), "边必须连接两个已定义的不同节点");
        require(row.mode != null && (sourceMode == null || row.mode == sourceMode), "边交通方式缺失或与配置文件槽位不符");
        require(row.mode == Mode.TRANSFER ? from.mode() != to.mode()
                        : from.mode() == row.mode && to.mode() == row.mode, "边与端点交通方式不符");
        Set<String> tags = row.tags == null ? Set.of() : Set.copyOf(row.tags);
        boolean waterDock = tags.contains("WATER_DOCK");
        require(row.minutes != null && (waterDock || row.minutes > 0), "minutes 必须大于 0");
        require(row.km != null && (waterDock || row.mode == Mode.TRANSFER || row.km > 0), "km 缺失或不合法");
        var metrics = new Metrics(metric(row.km), metric(row.minutes), metric(row.price), metric(row.carbonKg), metric(row.risk));
        validateLimits(row.limits);
        require(tags.stream().noneMatch(String::isBlank), "tags 不得包含空字符串");
        List<Position> shape = shape(row.geometry, from.position(), to.position());
        require(!waterDock || row.mode == Mode.WATER && metrics.equals(Metrics.ZERO)
                && shape.stream().allMatch(from.position()::equals), "水路码头别名必须与航道节点重合且代价为零");
        if (row.mode == Mode.WATER && tags.contains("STATION_LINK")
                && shape.stream().anyMatch(point -> !from.position().equals(point))) return;
        Envelope envelope = new Envelope();
        shape.forEach(p -> envelope.expandToInclude(p.lon(), p.lat()));
        if (Boolean.TRUE.equals(row.closed)) return;
        edges.add(new Edge(edges.size(), row.id, from, to, row.mode, value(row.edgeClass), value(row.operator),
                tags, row.limits, metrics, shape, envelope));
        if (bidirectional) {
            var reverse = new ArrayList<>(shape);
            Collections.reverse(reverse);
            edges.add(new Edge(edges.size(), reverseId, to, from, row.mode, value(row.edgeClass),
                    value(row.operator), tags, row.limits, metrics, List.copyOf(reverse), envelope));
        }
    }

    private static List<Position> shape(List<List<Double>> coordinates, Position from, Position to) {
        List<Position> shape = new ArrayList<>();
        if (coordinates == null) {
            shape.add(from);
            shape.add(to);
        } else {
            require(coordinates.size() >= 2, "geometry 至少需要两个坐标");
            for (List<Double> coordinate : coordinates) {
                require(coordinate != null && coordinate.size() == 2, "坐标格式应为 [lon,lat]");
                shape.add(point(coordinate.get(0), coordinate.get(1)));
            }
            require(Geo.km(from, shape.get(0)) <= 0.005 && Geo.km(to, shape.get(shape.size() - 1)) <= 0.005,
                    "geometry 首尾必须与端点吻合（容差 5 米）");
            shape.set(0, from);
            shape.set(shape.size() - 1, to);
        }
        for (int i = 1; i < shape.size(); i++) {
            require(!Geo.crossesAntimeridian(shape.get(i - 1), shape.get(i)), "geometry 相邻坐标不可跨越 180 度经线");
        }
        return List.copyOf(shape);
    }

    private static Position point(Double lon, Double lat) {
        require(lon != null && lat != null && Geo.valid(lon, lat), "无效经纬度");
        return new Position(lon, lat);
    }

    private static double metric(Double value) {
        require(value == null || Double.isFinite(value) && value >= 0 && value <= 1e9, "指标必须在 0 到 1e9 之间");
        return value == null ? 0 : value;
    }

    private static void validateLimits(Limits limits) {
        if (limits == null) return;
        for (Double value : new Double[]{limits.heightM(), limits.widthM(), limits.lengthM(), limits.weightT(),
                limits.axleT(), limits.draftM()}) {
            require(value == null || Double.isFinite(value) && value > 0 && value <= 1e9, "载具限值必须大于 0");
        }
        require(limits.minEmissionClass() == null || limits.minEmissionClass() >= 0, "排放等级不得为负数");
        require(limits.travelers() == null || !limits.travelers().isEmpty(), "travelers 列表不得为空");
    }

    private static String value(String input) { return input == null ? "" : input.strip(); }

    private static void checkId(String value, String label) {
        require(value != null && !value.isBlank() && value.length() <= 160 && value.equals(value.strip()), label + " 不合法");
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
