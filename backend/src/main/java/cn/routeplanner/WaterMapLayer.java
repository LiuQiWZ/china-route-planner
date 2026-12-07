package cn.routeplanner;

import com.fasterxml.jackson.annotation.JsonRawValue;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.locationtech.jts.geom.Envelope;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
final class WaterMapLayer {
    private static final int MAX_FEATURES = 2500;
    private static final int MAX_COORDINATE_CHARS = 2_000_000;
    private final WaterGeometry water;

    record Feature(String type, Map<String, Object> properties, @JsonRawValue String geometry) {}
    record Collection(String type, List<Feature> features) {}

    WaterMapLayer(WaterGeometry water) { this.water = water; }

    @GetMapping("/api/map/water-areas")
    ResponseEntity<Collection> waterAreas(@RequestParam double west, @RequestParam double south,
                                          @RequestParam double east, @RequestParam double north) {
        if (!Geo.valid(west, south) || !Geo.valid(east, north) || west >= east || south >= north
                || east - west > 16 || north - south > 12) {
            throw RouteException.bad("水面图层范围无效，请放大地图。");
        }
        var candidates = water.regions(new Envelope(west, east, south, north));
        candidates.sort(Comparator.comparingDouble((WaterGeometry.Region area) -> area.km2).reversed());
        var features = new ArrayList<Feature>();
        int characters = 0;
        for (var area : candidates) {
            if (area.json.length() > MAX_COORDINATE_CHARS - characters) continue;
            features.add(new Feature("Feature", Map.of(), area.json));
            characters += area.json.length();
            if (features.size() == MAX_FEATURES) break;
        }
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS))
                .body(new Collection("FeatureCollection", features));
    }
}
