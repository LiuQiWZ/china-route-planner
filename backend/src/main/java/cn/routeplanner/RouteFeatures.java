package cn.routeplanner;

import java.util.List;
import java.util.Objects;

import static cn.routeplanner.RoutingModel.RouteFeature;

final class RouteFeatures {
    private RouteFeatures() {}

    static void add(List<RouteFeature> features, RouteFeature next) {
        if (!features.isEmpty()) {
            var last = features.getLast();
            if (last.end() == next.start() && last.kind().equals(next.kind()) && last.name().equals(next.name())
                    && Objects.equals(last.heightM(), next.heightM()) && Objects.equals(last.weightT(), next.weightT())
                    && Objects.equals(last.draftM(), next.draftM())) {
                features.set(features.size() - 1, new RouteFeature(last.kind(), last.name(), last.start(), next.end(),
                        last.km() + next.km(), last.heightM(), last.weightT(), last.draftM()));
                return;
            }
        }
        features.add(next);
    }
}
