package cn.routeplanner;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.assertThat;

class MapAssetsTest {
    @TempDir Path tiles;

    @Test
    void returnsExactTileBeforeFallingBackToTheCorrectAncestorQuadrant() throws Exception {
        var image = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
        var graphics = image.createGraphics();
        graphics.setColor(Color.BLUE);
        graphics.fillRect(0, 0, 256, 256);
        graphics.setColor(Color.GREEN);
        graphics.fillRect(128, 0, 128, 128);
        graphics.dispose();
        Path root = Files.createDirectories(tiles.resolve("0/0")).resolve("0.png");
        ImageIO.write(image, "png", root.toFile());

        MapAssets assets = assets(true);
        var fallback = assets.tile(2, 3, 1, "png");
        assertThat(fallback.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(fallback.getHeaders().getFirst("X-Map-Tile-Native-Zoom")).isEqualTo("0");
        var rendered = ImageIO.read(new ByteArrayInputStream((byte[]) fallback.getBody()));
        assertThat(rendered.getWidth()).isEqualTo(256);
        assertThat(rendered.getRGB(128, 128)).isEqualTo(Color.GREEN.getRGB());

        Path exact = Files.createDirectories(tiles.resolve("2/3")).resolve("1.png");
        ImageIO.write(image, "png", exact.toFile());
        assertThat(assets.tile(2, 3, 1, "png").getBody()).isInstanceOf(FileSystemResource.class);
    }

    @Test
    void returnsNotFoundForInvalidCoordinatesOrDisabledFallback() throws Exception {
        assertThat(assets(true).tile(2, 4, 1, "png").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(assets(false).tile(2, 3, 1, "png").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void fillsTransparentPixelsAndKeepsOpaqueDetail() throws Exception {
        var parent = new BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB);
        var g = parent.createGraphics();
        g.setColor(Color.GREEN);
        g.fillRect(0, 0, 256, 256);
        g.dispose();
        Path root = Files.createDirectories(tiles.resolve("0/0")).resolve("0.png");
        ImageIO.write(parent, "png", root.toFile());

        var child = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
        g = child.createGraphics();
        g.setColor(Color.RED);
        g.fillRect(0, 0, 128, 256);
        g.dispose();
        Path exact = Files.createDirectories(tiles.resolve("1/0")).resolve("0.png");
        ImageIO.write(child, "png", exact.toFile());

        var response = assets(true).tile(1, 0, 0, "png");
        var rendered = ImageIO.read(new ByteArrayInputStream((byte[]) response.getBody()));
        assertThat(response.getHeaders().getFirst("X-Map-Tile-Native-Zoom")).isEqualTo("0");
        assertThat(rendered.getRGB(64, 128)).isEqualTo(Color.RED.getRGB());
        assertThat(rendered.getRGB(192, 128)).isEqualTo(Color.GREEN.getRGB());

        Files.write(exact, new byte[]{1, 2, 3});
        assertThat(assets(true).tile(1, 0, 0, "png").getHeaders().getFirst("X-Map-Tile-Native-Zoom")).isEqualTo("0");
    }

    private MapAssets assets(boolean fallback) {
        var map = new RouteConfig.MapLayer("", tiles.toString(), "png", "", "", List.of(35.0, 105.0), 5, 19, 14, fallback, null);
        return new MapAssets(new RouteConfig(null, map, null, null));
    }
}
