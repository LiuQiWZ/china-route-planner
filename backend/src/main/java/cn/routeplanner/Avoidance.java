package cn.routeplanner;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.Envelope;
import org.locationtech.jts.geom.Geometry;
import org.locationtech.jts.geom.LinearRing;
import org.locationtech.jts.geom.prep.PreparedGeometry;
import org.locationtech.jts.geom.prep.PreparedGeometryFactory;
import org.locationtech.jts.index.strtree.STRtree;

import static cn.routeplanner.NetworkGraph.Edge;
import static cn.routeplanner.RoutingModel.*;

final class Avoidance {
    static final double BLOCKED = Double.POSITIVE_INFINITY;

    private record Zone(Set<Mode> modes, double penalty, PreparedGeometry shape) {
        boolean applies(Mode mode) { return modes.isEmpty() || modes.contains(mode); }
    }

    private final STRtree index = new STRtree();
    private final boolean empty;
    private boolean roadAreas;

    Avoidance(List<Area> areas, RouteConfig.Search settings) {
        empty = areas == null || areas.isEmpty();
        if (!empty) {
            if (areas.size() > settings.maxAreas()) throw RouteException.bad("规避区数量超过上限");
            int vertices = 0;
            for (Area area : areas) {
                if (area == null || area.rings() == null || area.rings().isEmpty()) {
                    throw RouteException.bad("规避区须包含外环，可选内环（孔洞）");
                }
                for (var ring : area.rings()) {
                    if (ring == null || ring.size() > settings.maxAreaVertices() - vertices) {
                        throw RouteException.bad("规避区顶点数量超过上限");
                    }
                    vertices += ring.size();
                }
                var polygon = polygon(area.rings());
                Set<Mode> modes = SearchOptions.modes(area.modes(), true);
                roadAreas |= modes.isEmpty() || modes.contains(Mode.ROAD);
                double penalty = area.policy() == AvoidPolicy.PENALIZE
                        ? SearchOptions.number(area.penalty(), 150, 0, 1e6, "规避区惩罚") : BLOCKED;
                var zone = new Zone(modes, penalty, PreparedGeometryFactory.prepare(polygon));
                index.insert(polygon.getEnvelopeInternal(), zone);
            }
        }
        index.build();
    }

    private static Geometry polygon(List<List<List<Double>>> rings) {
        try {
            var shell = ring(rings.get(0));
            var holes = new LinearRing[rings.size() - 1];
            for (int i = 1; i < rings.size(); i++) holes[i - 1] = ring(rings.get(i));
            var polygon = Geo.FACTORY.createPolygon(shell, holes);
            if (!polygon.isValid() || polygon.getArea() <= 0) {
                throw RouteException.bad("规避区多边形无效，请检查自交、孔洞或重叠");
            }
            return polygon;
        } catch (IllegalArgumentException ex) {
            throw RouteException.bad("规避区环至少需要三个不同的顶点");
        }
    }

    private static LinearRing ring(List<List<Double>> positions) {
        List<Coordinate> coordinates = new ArrayList<>();
        for (var xy : positions) {
            if (xy == null || xy.size() != 2 || xy.get(0) == null || xy.get(1) == null || !Geo.valid(xy.get(0), xy.get(1))) {
                throw RouteException.bad("规避区坐标须为有效的 [经度,纬度]");
            }
            coordinates.add(new Coordinate(xy.get(0), xy.get(1)));
        }
        if (coordinates.size() < 3) throw RouteException.bad("规避区环至少需要三个不同的顶点");
        var first = coordinates.get(0);
        if (!first.equals2D(coordinates.get(coordinates.size() - 1))) coordinates.add(first);
        for (int i = 1; i < coordinates.size(); i++) {
            if (Math.abs(coordinates.get(i - 1).x - coordinates.get(i).x) > 180) {
                throw RouteException.bad("规避区相邻坐标不可跨越 180 度经线");
            }
        }
        return Geo.FACTORY.createLinearRing(coordinates.toArray(Coordinate[]::new));
    }

    boolean allowsSnap(Position requested, Position snapped, Mode mode) {
        if (Geo.crossesAntimeridian(requested, snapped)) return false;
        if (empty) return true;
        var shape = requested.equals(snapped)
                ? Geo.FACTORY.createPoint(Geo.coordinate(requested)) : Geo.line(List.of(requested, snapped));
        for (Object item : index.query(shape.getEnvelopeInternal())) {
            Zone zone = (Zone) item;
            if (zone.penalty == BLOCKED && zone.applies(mode) && zone.shape.intersects(shape)) return false;
        }
        return true;
    }

    boolean hasRoadAreas() { return roadAreas; }

    double roadPenalty(Envelope bounds, Supplier<Geometry> geometry) {
        return penalty(bounds, zone -> zone.applies(Mode.ROAD), geometry);
    }

    double waterPenalty(Envelope bounds, Supplier<Geometry> geometry) {
        return penalty(bounds, zone -> zone.applies(Mode.WATER), geometry);
    }

    double penalty(Edge edge) {
        return penalty(edge.envelope(), zone -> zone.applies(edge.mode()) || (edge.mode() == Mode.TRANSFER
                        && (zone.applies(edge.from().mode()) || zone.applies(edge.to().mode()))),
                () -> edge.envelope().getDiameter() == 0
                        ? Geo.FACTORY.createPoint(Geo.coordinate(edge.from().position())) : Geo.line(edge.geometry()));
    }

    private double penalty(Envelope bounds, java.util.function.Predicate<Zone> applies, Supplier<Geometry> geometry) {
        if (empty) return 0;
        Geometry shape = null;
        double penalty = 0;
        for (Object item : index.query(bounds)) {
            Zone zone = (Zone) item;
            if (!applies.test(zone)) continue;
            if (shape == null) shape = geometry.get();
            if (zone.shape.intersects(shape)) {
                if (zone.penalty == BLOCKED) return BLOCKED;
                penalty += zone.penalty;
            }
        }
        return penalty;
    }
}
