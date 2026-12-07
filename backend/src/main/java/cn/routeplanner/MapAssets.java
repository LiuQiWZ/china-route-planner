package cn.routeplanner;

import java.awt.RenderingHints;
import java.awt.Transparency;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/map")
final class MapAssets {
    private static final Map<String, MediaType> TILE_TYPES = Map.of(
            "png", MediaType.IMAGE_PNG, "jpg", MediaType.IMAGE_JPEG, "webp", MediaType.parseMediaType("image/webp"));

    record MapInfo(String tileUrl, String tileAttribution, String overlayUrl, List<Double> center, int zoom, int maxZoom, Integer tileMaxNativeZoom, String waterAreasUrl) {}

    private final Path directory;
    private final Path overlay;
    private final String format;
    private final boolean parentFallback;
    private final MapInfo info;

    MapAssets(RouteConfig config) {
        var map = config.map();
        directory = localPath(map.tileDirectory(), true);
        overlay = localPath(map.overlayPath(), false);
        format = map.tileFormat();
        parentFallback = map.tileParentFallback();
        String url = map.tileUrl() == null ? "" : map.tileUrl().strip();
        if (!TILE_TYPES.containsKey(format)) throw new IllegalArgumentException("tile-format 支持 png、jpg 或 webp");
        if (parentFallback && (directory == null || !"png".equals(format))) {
            throw new IllegalArgumentException("tile-parent-fallback 需要本地 PNG 瓦片目录");
        }
        if (!url.isBlank() && !(url.startsWith("https://") || url.startsWith("http://")
                || (url.startsWith("/") && !url.startsWith("//")))) {
            throw new IllegalArgumentException("tile-url 须使用 HTTP(S) URL 或同源绝对路径");
        }
        if (map.center() == null || map.center().size() != 2 || !Geo.valid(map.center().get(1), map.center().get(0))
                || map.zoom() < 0 || map.maxZoom() < map.zoom() || map.maxZoom() > 24) {
            throw new IllegalArgumentException("地图中心或缩放范围无效");
        }
        if (map.tileMaxNativeZoom() != null && (map.tileMaxNativeZoom() < 0 || map.tileMaxNativeZoom() > map.maxZoom())) {
            throw new IllegalArgumentException("tile-max-native-zoom 必须介于 0 和 max-zoom 之间");
        }
        info = new MapInfo(url.isBlank() && directory != null ? "/api/map/tiles/{z}/{x}/{y}." + format : url,
                map.tileAttribution(), overlay == null ? "" : "/api/map/overlay",
                map.center(), map.zoom(), map.maxZoom(), map.tileMaxNativeZoom(),
                (map.waterAreasPath() == null || map.waterAreasPath().isBlank())
                        && (config.openWater() == null || config.openWater().oceanAreasPath() == null
                            || config.openWater().oceanAreasPath().isBlank()) ? "" : "/api/map/water-areas?v=surface-4");
    }

    MapInfo info() { return info; }

    @GetMapping("/overlay")
    ResponseEntity<Resource> overlay() {
        if (overlay == null || !Files.isRegularFile(overlay)) return ResponseEntity.notFound().build();
        return file(overlay, MediaType.parseMediaType("application/geo+json"));
    }

    @GetMapping("/tiles/{z}/{x}/{y}.{extension}")
    ResponseEntity<?> tile(@PathVariable int z, @PathVariable int x, @PathVariable int y,
                           @PathVariable String extension) throws IOException {
        if (directory == null || !format.equals(extension) || z < 0 || z > (info.tileMaxNativeZoom() == null ? info.maxZoom() : info.tileMaxNativeZoom())
                || x < 0 || y < 0 || x >= (1 << z) || y >= (1 << z)) return ResponseEntity.notFound().build();
        Path path = tilePath(z, x, y);
        if (!parentFallback) {
            return Files.isRegularFile(path) ? file(path, TILE_TYPES.get(format)) : ResponseEntity.notFound().build();
        }

        var layers = new ArrayList<BufferedImage>();
        int baseZoom = z;
        for (int shift = 0; shift <= z; shift++) {
            Path source = shift == 0 ? path : tilePath(z - shift, x >> shift, y >> shift);
            BufferedImage image = readTile(source);
            if (image == null) continue;
            BufferedImage piece = shift == 0 ? image : cropParent(image, x, y, shift);
            int coverage = coverage(piece);
            if (coverage == Transparency.OPAQUE && shift == 0) return file(path, MediaType.IMAGE_PNG);
            if (coverage == 0) continue;
            layers.add(piece);
            baseZoom = z - shift;
            if (coverage == Transparency.OPAQUE) break;
        }
        if (layers.isEmpty()) return ResponseEntity.notFound().build();
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(10, TimeUnit.MINUTES))
                .header("X-Map-Tile-Native-Zoom", Integer.toString(baseZoom))
                .header("X-Content-Type-Options", "nosniff")
                .contentType(MediaType.IMAGE_PNG).body(compose(layers));
    }

    private Path tilePath(int z, int x, int y) {
        return directory.resolve(Integer.toString(z)).resolve(Integer.toString(x)).resolve(y + "." + format);
    }

    private static BufferedImage readTile(Path path) {
        if (!Files.isRegularFile(path)) return null;
        try {
            BufferedImage image = ImageIO.read(path.toFile());
            return image != null && image.getWidth() == 256 && image.getHeight() == 256 ? image : null;
        } catch (IOException ex) {
            return null;
        }
    }

    private static int coverage(BufferedImage image) {
        if (image.getTransparency() == Transparency.OPAQUE) return Transparency.OPAQUE;
        boolean visible = false;
        boolean transparent = false;
        int width = image.getWidth();
        int[] row = new int[width];
        for (int y = 0; y < image.getHeight(); y++) {
            image.getRGB(0, y, width, 1, row, 0, width);
            for (int pixel : row) {
                int alpha = pixel >>> 24;
                visible |= alpha > 0;
                transparent |= alpha < 255;
                if (visible && transparent) return Transparency.TRANSLUCENT;
            }
        }
        return visible ? Transparency.OPAQUE : 0;
    }

    private static BufferedImage cropParent(BufferedImage image, int x, int y, int shift) {
        int scale = 1 << shift;
        int width = image.getWidth();
        int height = image.getHeight();
        int column = x & (scale - 1);
        int row = y & (scale - 1);
        int left = (int) ((long) column * width / scale);
        int top = (int) ((long) row * height / scale);
        int right = Math.max(left + 1, (int) ((long) (column + 1) * width / scale));
        int bottom = Math.max(top + 1, (int) ((long) (row + 1) * height / scale));
        return image.getSubimage(left, top, right - left, bottom - top);
    }

    private static byte[] compose(List<BufferedImage> layers) throws IOException {
        var result = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
        var graphics = result.createGraphics();
        try {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            for (int i = layers.size() - 1; i >= 0; i--) {
                graphics.drawImage(layers.get(i), 0, 0, 256, 256, null);
            }
        } finally {
            graphics.dispose();
        }
        try (var bytes = new ByteArrayOutputStream()) {
            ImageIO.write(result, "png", bytes);
            return bytes.toByteArray();
        }
    }

    private static ResponseEntity<Resource> file(Path path, MediaType type) {
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(1, TimeUnit.HOURS))
                .header("X-Content-Type-Options", "nosniff").contentType(type).body(new FileSystemResource(path));
    }

    private static Path localPath(String value, boolean directory) {
        if (value == null || value.isBlank()) return null;
        Path path = Path.of(value).toAbsolutePath().normalize();
        if (!(directory ? Files.isDirectory(path) : Files.isRegularFile(path)) || !Files.isReadable(path)) {
            throw new IllegalArgumentException("地图文件或目录无法读取: " + path);
        }
        return path;
    }
}
