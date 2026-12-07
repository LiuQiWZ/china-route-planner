package cn.routeplanner;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.index.strtree.STRtree;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import static cn.routeplanner.RoutingModel.*;

@Component
final class RoadPlaces {
    record Place(String id, String name, Position position, String searchText) {}
    record Match(Place place, double distanceKm) {}

    private final Map<String, Place> byId;
    private final List<Place> places;
    private final STRtree index = new STRtree();

    RoadPlaces(RouteConfig config, RoadGraph road, ObjectMapper mapper) throws IOException {
        var entries = new LinkedHashMap<String, Place>();
        if (road.available()) {
            read(config.graphhopper().placesPath(), mapper, entries);
            read(config.graphhopper().extraPlacesPath(), mapper, entries);
        }
        byId = Map.copyOf(entries);
        places = List.copyOf(entries.values());
        for (Place place : places) index.insert(new Envelope(Geo.coordinate(place.position())), place);
        index.build();
    }

    private static void read(String location, ObjectMapper mapper, Map<String, Place> entries) throws IOException {
        if (location == null || location.isBlank()) return;
        Path file = Path.of(location);
        try (var raw = Files.newInputStream(file);
             var input = location.endsWith(".gz") ? new GZIPInputStream(raw) : raw) {
            var root = mapper.readTree(input);
            if (!"FeatureCollection".equals(root.path("type").asString("")) || !root.path("features").isArray()) {
                throw new IOException("地点目录必须是 GeoJSON FeatureCollection: " + file);
            }
            for (var feature : root.path("features")) {
                var geometry = feature.path("geometry");
                var coordinates = geometry.path("coordinates");
                var properties = feature.path("properties");
                String id = properties.path("id").asString("").strip();
                String name = properties.path("name").asString("").strip();
                String aliases = properties.path("aliases").asString("");
                if (!"Point".equals(geometry.path("type").asString("")) || !coordinates.isArray() || coordinates.size() != 2
                        || !coordinates.get(0).isNumber() || !coordinates.get(1).isNumber() || id.isBlank() || name.isBlank()) {
                    throw new IOException("地点目录存在无效记录: " + file);
                }
                double lon = coordinates.get(0).asDouble();
                double lat = coordinates.get(1).asDouble();
                var entry = new Place(id, name, new Position(lon, lat), (name + " " + aliases + " " + id).toLowerCase(Locale.ROOT));
                if (!Geo.valid(lon, lat) || entries.putIfAbsent(id, entry) != null) {
                    throw new IOException("地点目录存在无效坐标或重复 ID: " + id);
                }
            }
        }
    }

    Place get(String id) { return byId.get(id); }

    Match nearest(Position position, double radiusKm) {
        Match nearest = null;
        double best = radiusKm;
        for (var bounds : Geo.radiusEnvelopes(position, radiusKm)) {
            for (Object item : index.query(bounds)) {
                Place place = (Place) item;
                double distance = Geo.km(position, place.position());
                if (distance <= best) {
                    best = distance;
                    nearest = new Match(place, distance);
                }
            }
        }
        return nearest;
    }

    List<Place> find(String query, int limit) {
        String key = query.strip().toLowerCase(Locale.ROOT);
        Place exact = byId.get(query.strip());
        if (exact != null) return List.of(exact);
        if (key.isEmpty()) return places.stream().limit(limit).toList();
        return places.stream().filter(p -> p.searchText.contains(key))
                .sorted(java.util.Comparator.comparing(p -> !p.name.toLowerCase(Locale.ROOT).equals(key)))
                .limit(limit).toList();
    }
}
