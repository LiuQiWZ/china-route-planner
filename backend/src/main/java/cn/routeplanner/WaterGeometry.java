package cn.routeplanner;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.zip.GZIPInputStream;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LineString;
import org.locationtech.jts.geom.Location;
import org.locationtech.jts.geom.Point;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.Polygon;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.strtree.STRtree;
import org.locationtech.jts.operation.relateng.RelateNG;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static cn.routeplanner.RoutingModel.Position;

@Component
final class WaterGeometry {
    private static final Logger LOG = LoggerFactory.getLogger(WaterGeometry.class);
    static final class Region {
        final String json;
        final double km2;
        private volatile List<Piece> pieces;

        Region(String json, double km2) {
            this.json = json;
            this.km2 = km2;
        }

        List<Piece> pieces(ObjectMapper mapper) {
            if (pieces == null) {
                synchronized (this) {
                    if (pieces == null) {
                        Geometry geometry = geometry(mapper.readTree(json));
                        var parts = new ArrayList<Piece>(geometry.getNumGeometries());
                        for (int i = 0; i < geometry.getNumGeometries(); i++) {
                            var part = geometry.getGeometryN(i);
                            parts.add(new Piece(PreparedGeometryFactory.prepare(part), part.getEnvelopeInternal()));
                        }
                        pieces = List.copyOf(parts);
                    }
                }
            }
            return pieces;
        }
    }

    private final STRtree index = new STRtree();
    private final ObjectMapper mapper;
    private final boolean oceanAvailable;

    @Autowired
    WaterGeometry(RouteConfig config, ObjectMapper mapper) throws IOException {
        this(config.map().waterAreasPath(),
                config.openWater() == null ? null : config.openWater().oceanAreasPath(), mapper);
    }

    WaterGeometry(String inland, String ocean, ObjectMapper mapper) throws IOException {
        this.mapper = mapper;
        int inlandCount = load(inland);
        int oceanCount = load(ocean);
        oceanAvailable = oceanCount > 0;
        index.build();
        LOG.info("Loaded {} inland water areas from {}, {} ocean areas from {}", inlandCount, inland, oceanCount, ocean);
    }

    boolean available() { return oceanAvailable; }

    private int load(String location) throws IOException {
        if (location == null || location.isBlank()) return 0;
        int count = 0;
        try (var input = Files.newInputStream(Path.of(location));
             var decoded = location.endsWith(".gz") ? new GZIPInputStream(input) : input;
             var reader = new BufferedReader(new InputStreamReader(decoded, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                var row = mapper.readTree(line);
                var bounds = row.path("bounds");
                String type = row.path("geometry").path("type").asString("");
                if (bounds.size() != 4 || !row.path("geometry").path("coordinates").isArray()
                        || !(type.equals("Polygon") || type.equals("MultiPolygon"))) {
                    throw new IOException("水面数据格式错误: " + location + ":" + (count + 1));
                }
                double west = bounds.get(0).asDouble(), south = bounds.get(1).asDouble();
                double east = bounds.get(2).asDouble(), north = bounds.get(3).asDouble();
                if (!Geo.valid(west, south) || !Geo.valid(east, north) || west >= east || south >= north) {
                    throw new IOException("水面数据范围无效: " + location + ":" + (count + 1));
                }
                index.insert(new Envelope(west, east, south, north),
                        new Region(row.path("geometry").toString(), row.path("km2").asDouble()));
                count++;
            }
        }
        return count;
    }

    List<Region> regions(Envelope bounds) {
        var regions = new ArrayList<Region>();
        index.query(bounds, value -> regions.add((Region) value));
        return regions;
    }

    Surface surface(Envelope bounds) {
        return surface(bounds, () -> {});
    }

    Surface surface(Envelope bounds, Runnable check) {
        return new Surface(bounds, check);
    }

    private record Piece(PreparedGeometry shape, Envelope bounds) {}

    private record Interval(double start, double end) {
        static Interval within(Envelope bounds, Coordinate a, Coordinate b) {
            double dx = b.x - a.x, dy = b.y - a.y;
            double start = 0, end = 1;
            if (dx != 0) {
                double x1 = (bounds.getMinX() - a.x) / dx, x2 = (bounds.getMaxX() - a.x) / dx;
                start = Math.max(start, Math.min(x1, x2));
                end = Math.min(end, Math.max(x1, x2));
            } else if (a.x < bounds.getMinX() || a.x > bounds.getMaxX()) {
                return null;
            }
            if (dy != 0) {
                double y1 = (bounds.getMinY() - a.y) / dy, y2 = (bounds.getMaxY() - a.y) / dy;
                start = Math.max(start, Math.min(y1, y2));
                end = Math.min(end, Math.max(y1, y2));
            } else if (a.y < bounds.getMinY() || a.y > bounds.getMaxY()) {
                return null;
            }
            return start < end ? new Interval(start, end) : null;
        }

        static Coordinate at(double t, Coordinate a, Coordinate b, Envelope bounds) {
            if (t == 0) return a;
            if (t == 1) return b;
            return new Coordinate(Math.clamp(a.x + t * (b.x - a.x), bounds.getMinX(), bounds.getMaxX()),
                    Math.clamp(a.y + t * (b.y - a.y), bounds.getMinY(), bounds.getMaxY()));
        }
    }

    final class Surface {
        private final STRtree local = new STRtree();
        private final Runnable check;

        Surface(Envelope bounds, Runnable check) {
            this.check = check;
            for (Region region : regions(bounds)) {
                check.run();
                for (Piece piece : region.pieces(mapper)) {
                    if (bounds.intersects(piece.bounds())) local.insert(piece.bounds(), piece);
                }
            }
            local.build();
        }

        boolean covers(Position point) {
            var shape = Geo.FACTORY.createPoint(Geo.coordinate(point));
            for (Object item : local.query(shape.getEnvelopeInternal())) {
                if (((Piece) item).shape().covers(shape)) return true;
            }
            return false;
        }

        boolean covers(Envelope bounds) {
            return covers(Geo.FACTORY.toGeometry(bounds));
        }

        boolean covers(Position a, Position b) {
            if (a.equals(b)) return covers(a);
            if (Geo.crossesAntimeridian(a, b)) return false;
            return covers(Geo.line(List.of(a, b)));
        }

        private boolean covers(Geometry shape) {
            var candidates = local.query(shape.getEnvelopeInternal());
            for (Object item : candidates) {
                if (((Piece) item).shape().covers(shape)) return true;
            }
            if (candidates.size() < 2) return false;
            if (shape instanceof LineString line && coversAcrossBounds(line, candidates)) return true;

            // Overlapping non-rectangular pieces may cover a line together even
            // when none covers its whole interval inside its bounding box.
            List<PreparedGeometry> intersecting = new ArrayList<>();
            for (Object item : candidates) {
                var region = ((Piece) item).shape();
                if (region.intersects(shape)) intersecting.add(region);
            }
            if (intersecting.size() < 2) return false;
            Geometry remaining = shape;
            for (var region : intersecting) {
                if (!region.intersects(remaining)) continue;
                remaining = remaining.difference(region.getGeometry());
                if (remaining.isEmpty()) return true;
            }
            return false;
        }

        private boolean coversAcrossBounds(LineString line, List<?> candidates) {
            Coordinate a = line.getCoordinateN(0), b = line.getCoordinateN(1);
            var intervals = new ArrayList<Interval>(candidates.size());
            for (Object item : candidates) {
                var piece = (Piece) item;
                var bounds = piece.bounds();
                var interval = Interval.within(bounds, a, b);
                if (interval == null) continue;
                if (piece.shape().getGeometry().isRectangle() || piece.shape().covers(Geo.FACTORY.createLineString(
                        new Coordinate[]{Interval.at(interval.start(), a, b, bounds), Interval.at(interval.end(), a, b, bounds)}))) {
                    intervals.add(interval);
                }
            }
            intervals.sort(Comparator.comparingDouble(Interval::start));
            double covered = 0;
            for (var interval : intervals) {
                if (interval.start() > covered) return false;
                covered = Math.max(covered, interval.end());
                if (covered == 1) return true;
            }
            return false;
        }

        boolean connected(Position start, Position end) {
            var origins = containing(Geo.FACTORY.createPoint(Geo.coordinate(start)));
            var targetPoint = Geo.FACTORY.createPoint(Geo.coordinate(end));
            var targets = new HashSet<>(containing(targetPoint));
            if (origins.isEmpty() || targets.isEmpty()) return false;
            var pending = new PriorityQueue<Piece>(Comparator.comparingDouble(p -> p.bounds().distance(targetPoint.getEnvelopeInternal())));
            var seen = new HashSet<>(origins);
            pending.addAll(origins);
            while (!pending.isEmpty()) {
                check.run();
                var current = pending.remove();
                if (targets.contains(current)) return true;
                for (Object item : local.query(current.bounds())) {
                    var next = (Piece) item;
                    if (!seen.contains(next) && sharesWater(current, next)) {
                        if (targets.contains(next)) return true;
                        seen.add(next);
                        pending.add(next);
                    }
                }
            }
            return false;
        }

        private List<Piece> containing(Point point) {
            var pieces = new ArrayList<Piece>();
            for (Object item : local.query(point.getEnvelopeInternal())) {
                var piece = (Piece) item;
                if (piece.shape().covers(point)) pieces.add(piece);
            }
            return pieces;
        }

        private boolean sharesWater(Piece a, Piece b) {
            var common = a.bounds().intersection(b.bounds());
            if (common.getWidth() == 0 && common.getHeight() == 0) return false;
            Geometry left = a.shape().getGeometry(), right = b.shape().getGeometry();
            if (left.isRectangle() && right.isRectangle()) return true;
            if (!a.shape().intersects(right)) return false;
            var relation = RelateNG.relate(left, right);
            return relation.get(Location.INTERIOR, Location.INTERIOR) >= 1
                    || relation.get(Location.BOUNDARY, Location.BOUNDARY) >= 1;
        }

        Position nearest(Position point, double radiusKm) {
            var candidates = snapCandidates(point, radiusKm);
            return candidates.isEmpty() ? null : candidates.getFirst();
        }

        List<Position> snapCandidates(Position point, double radiusKm) {
            if (covers(point)) return List.of(point);
            var query = Geo.FACTORY.createPoint(Geo.coordinate(point));
            var candidates = new java.util.HashSet<Position>();
            for (Envelope bounds : Geo.radiusEnvelopes(point, radiusKm)) {
                for (Object item : local.query(bounds)) {
                    check.run();
                    var piece = (Piece) item;
                    var region = piece.shape().getGeometry();
                    Coordinate coordinate = org.locationtech.jts.operation.distance.DistanceOp.nearestPoints(query, region)[1];
                    var candidate = inside(piece.shape(), new Position(coordinate.x, coordinate.y));
                    if (candidate != null && Geo.km(point, candidate) <= radiusKm) candidates.add(candidate);
                }
            }
            return candidates.stream().sorted(java.util.Comparator.comparingDouble(p -> Geo.km(point, p)))
                    .limit(32).toList();
        }

        private Position inside(PreparedGeometry region, Position boundary) {
            if (region.covers(Geo.FACTORY.createPoint(Geo.coordinate(boundary)))) return boundary;
            // DistanceOp can round an edge projection a few ULPs outside a polygon.
            // Move only into verified water; never buffer water across dry gaps.
            for (double epsilon : new double[]{1e-10, 1e-9, 1e-8, 1e-7, 1e-6}) {
                for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) {
                    if (dx == 0 && dy == 0) continue;
                    var candidate = new Position(boundary.lon() + dx * epsilon, boundary.lat() + dy * epsilon);
                    if (region.covers(Geo.FACTORY.createPoint(Geo.coordinate(candidate)))) return candidate;
                }
            }
            return null;
        }
    }

    private static Geometry geometry(JsonNode node) {
        var coordinates = node.path("coordinates");
        if (node.path("type").asString().equals("Polygon")) return polygon(coordinates);
        var polygons = new Polygon[coordinates.size()];
        for (int i = 0; i < polygons.length; i++) polygons[i] = polygon(coordinates.get(i));
        return Geo.FACTORY.createMultiPolygon(polygons);
    }

    private static Polygon polygon(JsonNode rings) {
        if (rings.isEmpty()) return Geo.FACTORY.createPolygon();
        var holes = new LinearRing[rings.size() - 1];
        for (int i = 1; i < rings.size(); i++) holes[i - 1] = ring(rings.get(i));
        return Geo.FACTORY.createPolygon(ring(rings.get(0)), holes);
    }

    private static LinearRing ring(JsonNode points) {
        var coordinates = new Coordinate[points.size()];
        for (int i = 0; i < coordinates.length; i++) {
            var point = points.get(i);
            coordinates[i] = new Coordinate(point.get(0).asDouble(), point.get(1).asDouble());
        }
        return Geo.FACTORY.createLinearRing(coordinates);
    }
}
