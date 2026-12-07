package cn.routeplanner;

import com.graphhopper.GraphHopper;
import com.graphhopper.json.Statement;
import com.graphhopper.routing.DefaultWeightingFactory;
import com.graphhopper.routing.lm.LMConfig;
import com.graphhopper.routing.lm.LandmarkStorage;
import com.graphhopper.routing.lm.PrepareLandmarks;
import com.graphhopper.routing.weighting.AbstractAdjustedWeighting;
import com.graphhopper.routing.weighting.Weighting;
import com.graphhopper.storage.DAType;
import com.graphhopper.storage.Directory;
import com.graphhopper.storage.GHDirectory;
import com.graphhopper.util.CustomModel;
import com.graphhopper.util.EdgeIteratorState;
import com.graphhopper.util.PMap;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Optional landmark lower bounds built against the existing road graph. */
final class RoadLandmarks {
    private static final Logger LOG = LoggerFactory.getLogger(RoadLandmarks.class);
    enum Kind {
        AVOID_HIGHWAYS("avoid-highways-lm-v1"), DISTANCE("distance-lm-v1");

        final String directory;
        Kind(String directory) { this.directory = directory; }
    }

    record Index(Directory directory, LandmarkStorage storage) implements AutoCloseable {
        @Override public void close() { directory.close(); }
    }

    static Index open(GraphHopper hopper, String storage, Kind kind) throws IOException {
        var graph = hopper.getBaseGraph();
        var lookup = hopper.getEncodingManager();
        var model = new CustomModel().setDistanceInfluence(0.0);
        if (kind == Kind.AVOID_HIGHWAYS) {
            model.addToPriority(Statement.If("road_class == MOTORWAY", Statement.Op.MULTIPLY, "0"));
        }
        var travelTime = new DefaultWeightingFactory(graph, lookup).createWeighting(hopper.getProfile(RoadGraph.PROFILE),
                new PMap().putObject(CustomModel.KEY, model), true);
        Weighting lowerBound = kind == Kind.DISTANCE ? new DistanceLowerBound(travelTime) : travelTime;
        var config = new LMConfig(RoadGraph.PROFILE, lowerBound);
        String version = kind.directory;
        int landmarks = Math.min(12, Math.max(2, graph.getNodes() / 2));
        Path root = Path.of(graph.getDirectory().getLocation()).toAbsolutePath().normalize();
        Path target = root.resolve(version).normalize();
        if (!target.startsWith(root)) throw new IOException("公路加速索引目录无效");
        String identity = version + "|" + graph.getNodes() + "|" + graph.getEdges() + "|" + landmarks;
        Path manifest = target.resolve("complete.txt");
        if (!Files.isRegularFile(manifest) || !Files.readString(manifest).equals(identity)) {
            try (var channel = FileChannel.open(root.resolve(version + ".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock == null) throw new IOException("公路加速索引正在由另一个进程生成: " + version);
                if (!Files.isRegularFile(manifest) || !Files.readString(manifest).equals(identity)) {
                    Path stage = root.resolve("." + version + "-" + UUID.randomUUID()).normalize();
                    if (!stage.startsWith(root)) throw new IOException("公路加速索引临时目录无效");
                    Files.createDirectories(stage);
                    LOG.info("Preparing road landmarks in {} (one-time operation)", stage);
                    var preparationDirectory = new GHDirectory(stage.toString(), DAType.RAM_STORE);
                    try {
                        var preparation = new PrepareLandmarks(preparationDirectory, graph, lookup, config, landmarks);
                        preparation.setMinimumNodes(Math.max(2, Math.min(500_000, graph.getNodes() / 2)));
                        preparation.doWork();
                    } finally {
                        preparationDirectory.close();
                    }
                    Files.writeString(stage.resolve("complete.txt"), identity);
                    // Both paths are checked descendants of this graph's cache. Keep
                    // an incompatible cache for inspection instead of deleting it.
                    if (Files.exists(target)) Files.move(target, root.resolve(version + ".old-" + UUID.randomUUID()));
                    try {
                        Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE);
                    } catch (java.nio.file.AtomicMoveNotSupportedException ignored) {
                        Files.move(stage, target);
                    }
                }
            }
        }
        var directory = new GHDirectory(target.toString(), "MMAP".equals(storage) ? DAType.MMAP : DAType.RAM_STORE);
        try {
            var loaded = new LandmarkStorage(graph, lookup, directory, config, landmarks);
            if (!loaded.loadExisting()) throw new IOException("无法读取公路加速索引: " + target);
            LOG.info("Loaded road landmarks from {}", target);
            return new Index(directory, loaded);
        } catch (RuntimeException | IOException error) {
            directory.close();
            throw error;
        }
    }

    private static final class DistanceLowerBound extends AbstractAdjustedWeighting {
        DistanceLowerBound(Weighting travelTime) { super(travelTime); }

        @Override public double calcMinWeightPerDistance() { return 1; }

        @Override
        public double calcEdgeWeight(EdgeIteratorState edge, boolean reverse) {
            return Double.isFinite(superWeighting.calcEdgeWeight(edge, reverse))
                    ? edge.getDistance() : Double.POSITIVE_INFINITY;
        }

        @Override public String getName() { return "distance_lower_bound"; }
    }

    private RoadLandmarks() {}
}
