"""Index the OSM features needed by the offline national and regional basemap."""

import argparse
import math
from pathlib import Path
import sqlite3
import struct
import time

import osmium

REGIONS = [(110.05, 34.38, 114.77, 40.87), (115.21, 39.29, 117.73, 41.17)]
MAJOR = {"motorway": 1, "trunk": 2, "primary": 3, "secondary": 4, "tertiary": 5}
LOCAL = {"unclassified", "residential", "living_street", "road"}
MINOR = {"service", "track", "pedestrian", "cycleway", "footway", "path", "steps"}
PLACES = {"city": 1, "town": 2, "suburb": 3, "village": 4, "hamlet": 5}


def mercator(lon, lat):
    lat = max(-85.05112878, min(85.05112878, lat))
    return (lon + 180) / 360, (1 - math.asinh(math.tan(math.radians(lat))) / math.pi) / 2


def classify(tags, closed):
    road = tags.get("highway", "")
    if road:
        if road.endswith("_link"):
            return 9, MAJOR.get(road[:-5], 5), 1
        if road in MAJOR:
            return 9, MAJOR[road], 0
        if road in LOCAL:
            return 9, 6, 0
        if road in MINOR:
            return 9, 7, 0
    if tags.get("railway") in {"rail", "light_rail", "subway", "narrow_gauge"}:
        return 8, 1 if tags.get("railway") == "rail" else 2, 0
    if closed and (tags.get("natural") == "water" or tags.get("waterway") == "riverbank"
                   or tags.get("landuse") in {"reservoir", "basin"}):
        return 1, 1, 0
    if tags.get("waterway") in {"river", "canal", "stream"}:
        return 3, 2 if tags.get("waterway") == "stream" else 1, 0
    if closed and (tags.get("leisure") in {"park", "garden", "nature_reserve", "golf_course"}
                   or tags.get("landuse") in {"forest", "grass", "recreation_ground"}
                   or tags.get("natural") in {"wood", "grassland"}):
        return 2, 1, 0
    if closed and tags.get("building") not in {None, "no"}:
        return 5, 1, 0
    return None


def touches(a, b):
    return a[0] <= b[2] and a[2] >= b[0] and a[1] <= b[3] and a[3] >= b[1]


def index_osm(pbf, target):
    db = sqlite3.connect(target)
    db.executescript("""
        PRAGMA journal_mode=OFF;
        PRAGMA synchronous=OFF;
        CREATE TABLE features(id INTEGER PRIMARY KEY, layer INTEGER, rank INTEGER, flags INTEGER,
                              minzoom INTEGER, label TEXT, coords BLOB);
        CREATE VIRTUAL TABLE extent USING rtree(id, west, east, top, bottom);
    """)
    rows, boxes = [], []
    count = 0
    started = time.monotonic()

    def flush():
        db.executemany("INSERT INTO features VALUES(?,?,?,?,?,?,?)", rows)
        db.executemany("INSERT INTO extent VALUES(?,?,?,?,?)", boxes)
        db.commit()
        rows.clear()
        boxes.clear()

    def add(layer, rank, flags, minzoom, label, points):
        nonlocal count
        coordinates = [mercator(lon, lat) for lon, lat in points]
        xs, ys = zip(*coordinates)
        count += 1
        payload = struct.pack("<" + "ff" * len(coordinates), *(v for pt in coordinates for v in pt))
        rows.append((count, layer, rank, flags, minzoom, label, payload))
        boxes.append((count, min(xs), max(xs), min(ys), max(ys)))
        if len(rows) >= 8000:
            flush()

    selected = osmium.filter.KeyFilter("highway", "railway", "waterway", "natural", "water",
                                      "building", "landuse", "leisure", "place")
    for item in osmium.FileProcessor(pbf).with_locations("sparse_mem_array").with_filter(selected):
        if item.is_node():
            rank = PLACES.get(item.tags.get("place"))
            name = item.tags.get("name:zh") or item.tags.get("name")
            if rank and name:
                lon, lat = item.location.lon, item.location.lat
                if rank <= 2 or any(touches((lon, lat, lon, lat), bounds) for bounds in REGIONS):
                    add(10, rank, 0, {1: 7, 2: 9, 3: 11, 4: 12, 5: 14}[rank], name, [(lon, lat)])
            continue
        if not item.is_way() or len(item.nodes) < 2:
            continue
        kind = classify(item.tags, item.nodes[0].ref == item.nodes[-1].ref and len(item.nodes) >= 4)
        if kind is None:
            continue
        layer, rank, flags = kind
        points = [(node.lon, node.lat) for node in item.nodes if node.location.valid()]
        if len(points) < 2 or layer in {1, 2, 5} and (len(points) < 4 or points[0] != points[-1]):
            continue
        xs, ys = zip(*points)
        box = (min(xs), min(ys), max(xs), max(ys))
        regional = any(touches(box, region) for region in REGIONS)
        if not regional and (layer != 9 or rank > 3 or flags):
            continue
        if layer == 9:
            minzoom = {1: 7, 2: 8, 3: 8, 4: 10, 5: 11, 6: 12, 7: 13}[rank]
            if flags:
                minzoom = max(10, minzoom)
        else:
            minzoom = {1: 10, 2: 11, 3: 10 if rank == 1 else 13, 5: 14, 8: 10}[layer]
        label = item.tags.get("name:zh") or item.tags.get("name") or item.tags.get("ref") if layer == 9 else None
        add(layer, rank, flags, minzoom, label, points)
        if count % 250000 == 0:
            print(f"Indexed {count:,} features ({time.monotonic() - started:.0f}s)", flush=True)
    flush()
    db.close()
    print(f"Indexed {count:,} features in {time.monotonic() - started:.0f}s", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pbf", type=Path)
    parser.add_argument("index", type=Path)
    args = parser.parse_args()
    if args.index.exists():
        parser.error("Index already exists, choose a new path")
    index_osm(args.pbf, args.index)
