"""Convert already connected GIS network features to the routing NDJSON format."""

import argparse
import gzip
import json
from pathlib import Path
import tempfile

MODES = ("ROAD", "RAIL", "AIR", "WATER", "TRANSFER")
EDGE_FIELDS = {
    "id", "from", "to", "mode", "bidirectional", "edgeClass", "operator", "tags", "limits",
    "closed", "km", "minutes", "price", "carbonKg", "risk",
}


def open_input(path):
    if path.suffix == ".gz":
        return gzip.open(path, "rt", encoding="utf-8-sig")
    return path.open(encoding="utf-8-sig")


def features(stream, ndjson):
    if ndjson:
        for line in stream:
            if line.strip():
                yield json.loads(line)
        return
    document = json.load(stream)
    if document.get("type") != "FeatureCollection" or not isinstance(document.get("features"), list):
        raise ValueError("GeoJSON input must be a FeatureCollection")
    yield from document["features"]


def point(coords):
    if not isinstance(coords, list) or len(coords) != 2:
        raise ValueError("expected WGS84 position [lon,lat]")
    lon, lat = coords
    if any(type(value) not in (int, float) for value in coords) or not (-180 <= lon <= 180 and -90 <= lat <= 90):
        raise ValueError("expected WGS84 position [lon,lat]")
    return lon, lat


def row(feature, default_mode):
    if feature.get("type") != "Feature":
        raise ValueError("expected GeoJSON Feature")
    props = feature.get("properties")
    geometry = feature.get("geometry")
    if not isinstance(props, dict) or not isinstance(geometry, dict):
        raise ValueError("feature needs properties and geometry objects")
    identifier = props.get("id", feature.get("id"))
    if not isinstance(identifier, str) or not identifier.strip():
        raise ValueError("feature needs a string id")
    mode = props.get("mode", default_mode)
    if mode not in MODES:
        raise ValueError("feature needs mode or --mode")
    coords = geometry.get("coordinates")
    if geometry.get("type") == "Point":
        if mode == "TRANSFER":
            raise ValueError("a point must belong to ROAD, RAIL, AIR or WATER")
        lon, lat = point(coords)
        return {"type": "node", "id": identifier, "name": props.get("name"), "mode": mode, "lon": lon, "lat": lat}
    if geometry.get("type") != "LineString" or not isinstance(coords, list) or len(coords) < 2:
        raise ValueError("expected Point or LineString")
    edge = {key: value for key, value in props.items() if key in EDGE_FIELDS}
    for key in ("from", "to"):
        if not isinstance(edge.get(key), str) or not edge[key].strip():
            raise ValueError(f"edge needs a string {key} node id")
    for key in ("km", "minutes"):
        if type(edge.get(key)) not in (int, float):
            raise ValueError(f"edge needs numeric {key}")
    return dict(edge, type="edge", id=identifier, mode=mode, geometry=[point(p) for p in coords])


def convert(source, destination, mode, ndjson):
    if source.resolve() == destination.resolve():
        raise ValueError("input and output paths must differ")
    with tempfile.NamedTemporaryFile(dir=destination.parent, delete=False) as temp:
        staging = Path(temp.name)
    try:
        writer = gzip.open(staging, "wt", encoding="utf-8") if destination.suffix == ".gz" else staging.open("w", encoding="utf-8")
        with writer, open_input(source) as stream:
            count = 0
            for count, feature in enumerate(features(stream, ndjson), 1):
                try:
                    payload = row(feature, mode)
                    writer.write(json.dumps(payload, ensure_ascii=False, allow_nan=False, separators=(",", ":")) + "\n")
                except (TypeError, ValueError, AttributeError) as error:
                    raise ValueError(f"feature {count}: {error}") from error
            if not count:
                raise ValueError("input has no features")
        staging.replace(destination)
        return count
    finally:
        staging.unlink(missing_ok=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--mode", choices=MODES, help="default mode for features without a mode property")
    parser.add_argument("--geojsonl", action="store_true", help="read one GeoJSON Feature per line")
    options = parser.parse_args()
    try:
        count = convert(options.source, options.destination, options.mode, options.geojsonl)
    except (OSError, ValueError, TypeError, AttributeError) as error:
        parser.exit(1, f"{error}\n")
    print(f"Wrote {count} records to {options.destination}")


if __name__ == "__main__":
    main()
