"""Render Natural Earth land, water and labels as offline Web Mercator XYZ tiles."""

import argparse
import math
from pathlib import Path
from tempfile import NamedTemporaryFile
from urllib.request import urlopen
from zipfile import is_zipfile
import shutil

from PIL import Image, ImageDraw, ImageFont
import shapefile

SIZE = 256
REGION = (62, 8, 150, 60)
LAND = "#f1f1e6"
WATER = "#d3e6f0"
COAST = "#afc7d0"
RIVER = "#b1cfdc"
DATA = {
    "land": ("50m_physical", "ne_50m_land"),
    "lakes": ("50m_physical", "ne_50m_lakes"),
    "rivers": ("50m_physical", "ne_50m_rivers_lake_centerlines"),
    "places": ("10m_cultural", "ne_10m_populated_places"),
}


def source(cache, kind):
    directory, name = DATA[kind]
    archive = cache / (name + ".zip")
    if is_zipfile(archive):
        return archive
    url = f"https://naturalearth.s3.amazonaws.com/{directory}/{archive.name}"
    with NamedTemporaryFile(dir=cache, delete=False) as file:
        staging = Path(file.name)
        try:
            with urlopen(url, timeout=60) as response:
                shutil.copyfileobj(response, file)
        except BaseException:
            file.close()
            staging.unlink(missing_ok=True)
            raise
    try:
        if not is_zipfile(staging):
            raise ValueError(f"Invalid Natural Earth ZIP: {url}")
        staging.replace(archive)
    finally:
        staging.unlink(missing_ok=True)
    return archive


def mercator(lon, lat):
    bounded = max(-85.05112878, min(85.05112878, lat))
    x = (lon + 180) / 360
    y = (1 - math.asinh(math.tan(math.radians(bounded))) / math.pi) / 2
    return x, max(0, min(1, y))


def paths(archive, polygons):
    geometries = []
    with shapefile.Reader(str(archive)) as reader:
        for shape in reader.iterShapes():
            indices = [*shape.parts, len(shape.points)]
            for start, end in zip(indices, indices[1:]):
                coords = shape.points[start:end]
                if len(coords) < (3 if polygons else 2):
                    continue
                hole = polygons and sum(x1 * y2 - x2 * y1 for (x1, y1), (x2, y2) in zip(coords, coords[1:])) > 0
                xy = [mercator(lon, lat) for lon, lat in coords]
                x, y = zip(*xy)
                geometries.append(((min(x), min(y), max(x), max(y)), hole, xy))
    return geometries


def cities(archive):
    west, south, east, north = REGION
    labels = []
    with shapefile.Reader(str(archive)) as reader:
        for item in reader.iterShapeRecords(fields=["NAME", "NAME_ZH", "SCALERANK"]):
            name = (item.record["NAME_ZH"] or item.record["NAME"] or "").strip()
            rank = item.record["SCALERANK"]
            lon, lat = item.shape.points[0]
            if name and rank is not None and rank <= 6 and west <= lon <= east and south <= lat <= north:
                labels.append((rank, name, mercator(lon, lat)))
    return sorted(labels)


def tiles_for(zoom):
    n = 2 ** zoom
    if zoom <= 4:
        return 0, 0, n - 1, n - 1
    west, south, east, north = REGION
    left, top = mercator(west, north)
    right, bottom = mercator(east, south)
    return int(left * n), int(top * n), int(right * n), int(bottom * n)


def intersects(a, b):
    return a[0] < b[2] and a[2] > b[0] and a[1] < b[3] and a[3] > b[1]


def draw_paths(canvas, groups, bounds, pixel, kind, zoom):
    for box, hole, xy in groups:
        # Use inclusive bounds so a vertical or horizontal line stays visible.
        if box[2] < bounds[0] or box[0] > bounds[2] or box[3] < bounds[1] or box[1] > bounds[3]:
            continue
        points = [pixel(x, y) for x, y in xy]
        if kind == "rivers":
            canvas.line(points, fill=RIVER, width=1 if zoom < 7 else 2)
        else:
            water = (kind == "lakes") != hole
            canvas.polygon(points, fill=WATER if water else LAND, outline=COAST)


def draw_cities(canvas, labels, bounds, pixel, zoom, font_path):
    if zoom < 3:
        return
    font = ImageFont.truetype(str(font_path), 13 if zoom >= 5 else 11)
    occupied = []
    max_rank = {3: 2, 4: 3, 5: 4, 6: 5, 7: 6}[zoom]
    for rank, name, (x, y) in labels:
        if rank > max_rank:
            break
        if not (bounds[0] <= x <= bounds[2] and bounds[1] <= y <= bounds[3]):
            continue
        px, py = pixel(x, y)
        left, top, right, bottom = canvas.textbbox((px, py - 4), name, anchor="mb", font=font, stroke_width=2)
        box = (left - 3, top - 2, right + 3, max(bottom + 2, py + 4))
        if any(intersects(box, used) for used in occupied):
            continue
        occupied.append(box)
        canvas.ellipse((px - 2, py - 2, px + 2, py + 2), fill="#6f8498")
        canvas.text((px, py - 4), name, anchor="mb", font=font, fill="#324c62",
                    stroke_width=1, stroke_fill="#f7f7f1")


def render(output, zoom, layers, labels, font_path):
    left, top, right, bottom = tiles_for(zoom)
    n = 2 ** zoom
    bounds = (left / n, top / n, (right + 1) / n, (bottom + 1) / n)
    size = ((right - left + 1) * SIZE, (bottom - top + 1) * SIZE)
    image = Image.new("RGB", size, WATER)
    canvas = ImageDraw.Draw(image)
    span = SIZE * n

    def pixel(x, y):
        return round(x * span - left * SIZE), round(y * span - top * SIZE)

    for kind in ("land", "lakes", "rivers"):
        draw_paths(canvas, layers[kind], bounds, pixel, kind, zoom)
    draw_cities(canvas, labels, bounds, pixel, zoom, font_path)

    for x in range(left, right + 1):
        directory = output / str(zoom) / str(x)
        directory.mkdir(parents=True, exist_ok=True)
        for y in range(top, bottom + 1):
            dx, dy = (x - left) * SIZE, (y - top) * SIZE
            tile = image.crop((dx, dy, dx + SIZE, dy + SIZE)).quantize(colors=96)
            tile.save(directory / f"{y}.png", compress_level=5)
    return (right - left + 1) * (bottom - top + 1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True, help="Natural Earth source ZIP cache")
    parser.add_argument("--output", type=Path, required=True, help="output XYZ tile directory")
    parser.add_argument("--font", type=Path, required=True, help="font with Chinese glyphs")
    args = parser.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    archives = {kind: source(args.cache, kind) for kind in DATA}
    layers = {kind: paths(archives[kind], kind != "rivers") for kind in ("land", "lakes", "rivers")}
    labels = cities(archives["places"])
    total = 0
    for zoom in range(8):
        count = render(args.output, zoom, layers, labels, args.font)
        total += count
        print(f"z{zoom}: {count} tiles", flush=True)
    print(f"Saved {total} tiles to {args.output.resolve()}")


if __name__ == "__main__":
    main()
