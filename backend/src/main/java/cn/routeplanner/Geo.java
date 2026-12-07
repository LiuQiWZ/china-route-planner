package cn.routeplanner;

import java.util.List;
import org.locationtech.jts.geom.Coordinate;
import org.locationtech.jts.geom.GeometryFactory;
import org.locationtech.jts.geom.LineString;

import static cn.routeplanner.RoutingModel.Position;

final class Geo {
    static final double EARTH_KM = 6371.0088;
    static final GeometryFactory FACTORY = new GeometryFactory();

    private Geo() {}

    static boolean valid(double lon, double lat) {
        return Double.isFinite(lon) && Double.isFinite(lat)
                && lon >= -180 && lon <= 180 && lat >= -90 && lat <= 90;
    }

    static double km(Position a, Position b) {
        double dLat = Math.toRadians(b.lat() - a.lat());
        double dLon = Math.toRadians(b.lon() - a.lon());
        double hav = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(a.lat())) * Math.cos(Math.toRadians(b.lat()))
                * Math.pow(Math.sin(dLon / 2), 2);
        return 2 * EARTH_KM * Math.asin(Math.sqrt(Math.min(1, Math.max(0, hav))));
    }

    static List<org.locationtech.jts.geom.Envelope> radiusEnvelopes(Position point, double radius) {
        double delta = Math.toDegrees(radius / EARTH_KM) + 1e-8;
        double extremeLat = Math.min(90, Math.abs(point.lat()) + delta);
        double lonDelta = Math.min(180, delta / Math.cos(Math.toRadians(extremeLat)));
        double left = point.lon() - lonDelta, right = point.lon() + lonDelta;
        double bottom = Math.max(-90, point.lat() - delta), top = Math.min(90, point.lat() + delta);
        var windows = new java.util.ArrayList<org.locationtech.jts.geom.Envelope>(2);
        windows.add(new org.locationtech.jts.geom.Envelope(Math.max(-180, left), Math.min(180, right), bottom, top));
        if (left < -180) windows.add(new org.locationtech.jts.geom.Envelope(left + 360, 180, bottom, top));
        if (right > 180) windows.add(new org.locationtech.jts.geom.Envelope(-180, right - 360, bottom, top));
        return windows;
    }

    static Coordinate coordinate(Position point) {
        return new Coordinate(point.lon(), point.lat());
    }

    static LineString line(List<Position> points) {
        return FACTORY.createLineString(points.stream().map(Geo::coordinate).toArray(Coordinate[]::new));
    }

    static boolean crossesAntimeridian(Position a, Position b) {
        return Math.abs(a.lon() - b.lon()) > 180;
    }
}
