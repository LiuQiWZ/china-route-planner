"""Convert full-resolution OSM water/land polygon ZIPs to tiled routing NDJSON.

Requires shapely >= 2 and pyshp >= 2.3. The ZIPs stay intact; temporary SHP/SHX
files are removed after reading. Only the requested WGS84 region is retained.
"""
import argparse
import gzip
import json
import math
import shutil
import time
import zipfile
from pathlib import Path
from tempfile import TemporaryDirectory

import shapefile
from shapely import STRtree, get_parts, make_valid, union_all
from shapely.geometry import box, mapping, shape


def polygons(geometry):
    if geometry.is_empty:
        return
    if geometry.geom_type == "Polygon":
        yield geometry
    elif geometry.geom_type in ("MultiPolygon", "GeometryCollection"):
        for part in get_parts(geometry):
            yield from polygons(part)


def read_archive(path, bounds):
    region = box(*bounds)
    selected = []
    with zipfile.ZipFile(path) as archive, TemporaryDirectory(prefix="osm-polygons-") as folder:
        names = [n for n in archive.namelist() if n.lower().endswith(".shp")]
        if len(names) != 1:
            raise ValueError(f"Expected exactly one SHP in {path}")
        stem = names[0][:-4]
        projection = archive.read(stem + ".prj").decode("utf-8")
        if "WGS_1984" not in projection or not projection.lstrip().startswith("GEOGCS"):
            raise ValueError(f"Expected geographic WGS84 coordinates in {path}")
        # Extract fixed filenames, never paths supplied by the archive. Local seeks
        # allow bbox filtering without decompressing the 1+ GB SHP repeatedly.
        for suffix in (".shp", ".shx"):
            with archive.open(stem + suffix) as source, open(Path(folder) / ("data" + suffix), "wb") as target:
                shutil.copyfileobj(source, target, 1024 * 1024)
        with open(Path(folder) / "data.shp", "rb") as shp, open(Path(folder) / "data.shx", "rb") as shx:
            with shapefile.Reader(shp=shp, shx=shx) as reader:
                for item in reader.iterShapes(bbox=bounds):
                    geometry = shape(item.__geo_interface__)
                    if not geometry.is_valid:
                        geometry = make_valid(geometry)
                    selected.extend(polygons(geometry.intersection(region)))
    if not selected:
        raise ValueError(f"No polygons in the requested region: {path}")
    print(f"Read {len(selected)} regional polygons from {path.name}", flush=True)
    return selected


def tile_water(tile, water, water_index, land, land_index):
    water_ids = water_index.query(tile, predicate="intersects")
    if not len(water_ids):
        return []
    wet = union_all([water[int(i)].intersection(tile) for i in water_ids])
    land_ids = land_index.query(tile, predicate="intersects")
    if len(land_ids):
        dry = union_all([land[int(i)].intersection(tile) for i in land_ids])
        wet = wet.difference(dry)
    if not wet.is_valid:
        wet = make_valid(wet)
    return [part for part in polygons(wet) if part.area > 1e-14]


def run(args):
    started = time.monotonic()
    water = read_archive(args.water, args.bounds)
    land = read_archive(args.land, args.bounds)
    water_index, land_index = STRtree(water), STRtree(land)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    count = coordinates = 0
    west, south, east, north = args.bounds
    nx, ny = math.ceil((east - west) / args.tile_degrees), math.ceil((north - south) / args.tile_degrees)
    # Stage on the destination filesystem so replacing a completed file is atomic.
    with TemporaryDirectory(prefix=".ocean-import-", dir=args.output.parent) as folder:
        stage = Path(folder) / args.output.name
        with gzip.open(stage, "wt", encoding="utf-8", compresslevel=3) as output:
            for x in range(nx):
                left = west + x * args.tile_degrees
                for y in range(ny):
                    bottom = south + y * args.tile_degrees
                    tile = box(left, bottom, min(east, left + args.tile_degrees), min(north, bottom + args.tile_degrees))
                    for polygon in tile_water(tile, water, water_index, land, land_index):
                        # Keep every source vertex, including small islands and narrow
                        # straits. Routing and the map consume the same geometry.
                        row = {"bounds": polygon.bounds,
                               "km2": polygon.area * 12320 * math.cos(math.radians(polygon.centroid.y)),
                               "geometry": mapping(polygon)}
                        output.write(json.dumps(row, separators=(",", ":"), allow_nan=False) + "\n")
                        count += 1
                        coordinates += len(polygon.exterior.coords) + sum(len(r.coords) for r in polygon.interiors)
                if x % max(1, nx // 20) == 0:
                    print(f"Tiled {x + 1}/{nx} longitude columns; {count} water polygons", flush=True)
        if not count:
            raise ValueError("No ocean polygons generated; existing output was retained")
        metadata = {"source": "OSM full-resolution water polygons minus OSM full-resolution land polygons",
                    "bounds": args.bounds, "tileDegrees": args.tile_degrees, "simplificationDegrees": 0,
                    "polygons": count, "coordinates": coordinates,
                    "inputPolygons": {"water": len(water), "land": len(land)},
                    "archives": [{"name": p.name, "bytes": p.stat().st_size,
                                  "modifiedNs": p.stat().st_mtime_ns} for p in (args.water, args.land)],
                    "elapsedSeconds": round(time.monotonic() - started, 2)}
        report = Path(folder) / "metadata.json"
        report.write_text(json.dumps(metadata, indent=2) + "\n", encoding="utf-8")
        stage.replace(args.output)
        report.replace(args.output.with_suffix(".metadata.json"))
    print(json.dumps(metadata), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("water", type=Path)
    parser.add_argument("land", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--bounds", type=float, nargs=4, default=[100, 0, 140, 55])
    parser.add_argument("--tile-degrees", type=float, default=0.25)
    args = parser.parse_args()
    if not (-180 <= args.bounds[0] < args.bounds[2] <= 180 and -85 <= args.bounds[1] < args.bounds[3] <= 85):
        parser.error("--bounds must be west south east north in geographic WGS84")
    if not math.isfinite(args.tile_degrees) or not 0.05 <= args.tile_degrees <= 1:
        parser.error("--tile-degrees must be between 0.05 and 1")
    if args.output.resolve() in (args.water.resolve(), args.land.resolve()):
        parser.error("output must not overwrite an input archive")
    run(args)
