
"""Build coastal water polygons from local OSM coastlines and Natural Earth land."""
import argparse
import gzip
import json
import math
from pathlib import Path
import hashlib
import zipfile

import osmium
import shapefile
from shapely import STRtree, get_parts, make_valid, polygonize, union_all
from shapely.geometry import LineString, Point, box, mapping, shape


def coastal_lines(pbf, cache):
    stats = pbf.stat()
    identity = str(pbf.resolve()) + "|" + str(stats.st_size) + "|" + str(stats.st_mtime_ns)
    key = hashlib.sha256(identity.encode()).hexdigest()[:12]
    subset = cache / ("coastlines-" + key + ".osm.pbf")
    if not subset.exists():
        with osmium.BackReferenceWriter(subset, pbf) as writer:
            processor = osmium.FileProcessor(pbf, osmium.osm.WAY)
            processor.with_filter(osmium.filter.TagFilter(("natural", "coastline")))
            for way in processor:
                writer.add(way)
    lines = []
    for way in osmium.FileProcessor(subset).with_locations().with_filter(osmium.filter.EntityFilter(osmium.osm.WAY)):
        if way.tags.get("natural") != "coastline":
            continue
        points = [(node.lon, node.lat) for node in way.nodes if node.location.valid()]
        if len(points) >= 2:
            lines.append(LineString(points))
    print(f"Read {len(lines)} OSM coastline ways", flush=True)
    return lines


def land_polygons(archive, region):
    with zipfile.ZipFile(archive) as source:
        name = next(name[:-4] for name in source.namelist() if name.endswith(".shp"))
        with source.open(name + ".shp") as shp, source.open(name + ".dbf") as dbf, source.open(name + ".shx") as shx:
            reader = shapefile.Reader(shp=shp, dbf=dbf, shx=shx)
            return [make_valid(shape(item.__geo_interface__)).intersection(region)
                    for item in reader.iterShapes() if box(*item.bbox).intersects(region)]


def land_side(cell, lines, index):
    # Determine the side from a point immediately inside a boundary, so concave bays
    # and nearby islands do not change the orientation test.
    for i in index.query(cell.boundary):
        line = lines[int(i)]
        shared = cell.boundary.intersection(line)
        for part in get_parts(shared):
            if part.geom_type != "LineString" or part.length < 0.000001:
                continue
            midpoint = part.interpolate(.5, normalized=True)
            distance = line.project(midpoint)
            delta = min(.000002, line.length / 4)
            a = line.interpolate(max(0, distance - delta))
            b = line.interpolate(min(line.length, distance + delta))
            dx, dy = b.x - a.x, b.y - a.y
            length = math.hypot(dx, dy)
            if not length:
                continue
            for epsilon in (1e-7, 1e-6, 1e-5):
                left = Point(midpoint.x - dy / length * epsilon, midpoint.y + dx / length * epsilon)
                right = Point(midpoint.x + dy / length * epsilon, midpoint.y - dx / length * epsilon)
                if cell.contains(left):
                    return True
                if cell.contains(right):
                    return False
    return None


def run(args):
    args.cache.mkdir(parents=True, exist_ok=True)
    lines = coastal_lines(args.pbf, args.cache)
    index = STRtree(lines)
    bounds = box(*args.bounds)
    land = union_all(land_polygons(args.land, bounds))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    stage = args.output.with_suffix(".tmp")
    count = fallback = 0
    with gzip.open(stage, "wt", encoding="utf-8", compresslevel=3) as output:
        for x in range(math.floor(args.bounds[0]), math.ceil(args.bounds[2])):
            for y in range(math.floor(args.bounds[1]), math.ceil(args.bounds[3])):
                tile = box(x, y, x + 1, y + 1).intersection(bounds)
                ids = index.query(tile)
                clipped = [part for i in ids for part in get_parts(lines[i].intersection(tile))
                           if part.geom_type == "LineString" and part.length > 0]
                if not clipped:
                    water = tile.difference(land)
                else:
                    # Closed islands and shores that meet tile borders partition the tile.
                    network = union_all([tile.boundary, *clipped])
                    cells = list(get_parts(polygonize(list(get_parts(network)))))
                    nearest = STRtree(clipped)
                    water_cells = []
                    for cell in cells:
                        side = land_side(cell, clipped, nearest)
                        if side is None:
                            if not land.covers(cell.representative_point()):
                                water_cells.append(cell)
                            fallback += 1
                        elif not side:
                            water_cells.append(cell)
                    water = union_all(water_cells)
                # Keep the independent land mask as a conservative guard against broken or
                # incorrectly oriented coastlines in an extract.
                water = water.difference(land)
                for polygon in get_parts(water):
                    if polygon.geom_type != "Polygon" or polygon.area <= 1e-12:
                        continue
                    polygon = polygon.simplify(0.000008, preserve_topology=True)
                    record = {"bounds": polygon.bounds,
                              "km2": polygon.area * 12320 * math.cos(math.radians(y + .5)),
                              "geometry": mapping(polygon)}
                    output.write(json.dumps(record, separators=(",", ":")) + "\n")
                    count += 1
            if x % 5 == 0:
                print(f"Completed longitude {x}", flush=True)
    stage.replace(args.output)
    metadata = {"bounds": args.bounds, "polygons": count, "coastlineWays": len(lines),
                "source": "Local OSM natural=coastline, constrained by Natural Earth 1:10m land",
                "backgroundFallbackCells": fallback}
    args.output.with_suffix(".metadata.json").write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(metadata), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pbf", type=Path)
    parser.add_argument("land", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--bounds", type=float, nargs=4, default=[100, 0, 140, 55])
    args = parser.parse_args()
    if not (len(args.bounds) == 4 and -180 <= args.bounds[0] < args.bounds[2] <= 180
            and -85 <= args.bounds[1] < args.bounds[3] <= 85):
        parser.error("bounds must be west south east north")
    run(args)
