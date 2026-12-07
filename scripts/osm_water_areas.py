
"""Extract inland and coastal water polygons for the offline route map."""
import argparse
import gzip
import json
import math
from pathlib import Path
from tempfile import TemporaryDirectory

import osmium
from shapely.geometry import mapping, shape
from shapely.errors import GEOSException


def is_water(tags):
    return (tags.get("natural") == "water" or tags.get("waterway") == "riverbank"
            or tags.get("landuse") == "reservoir")


def extract(source, target, minimum_area, simplification=0):
    target.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=target.parent, prefix=".water-areas-") as folder:
        work = Path(folder)
        subset = work / "areas.osm.pbf"
        processor = osmium.FileProcessor(source, osmium.osm.WAY | osmium.osm.RELATION)
        processor.with_filter(osmium.filter.KeyFilter("natural", "waterway", "landuse"))
        with osmium.BackReferenceWriter(subset, source) as writer:
            for item in processor:
                if not is_water(item.tags):
                    continue
                if ((item.is_way() and item.is_closed())
                        or (item.is_relation() and item.tags.get("type") == "multipolygon")):
                    writer.add(item)

        output = work / target.name
        area_count = 0
        factory = osmium.geom.GeoJSONFactory()
        with gzip.open(output, "wt", encoding="utf-8", compresslevel=3) as file:
            areas = osmium.FileProcessor(subset).with_areas().with_filter(osmium.filter.EntityFilter(osmium.osm.AREA))
            for area in areas:
                if not is_water(area.tags):
                    continue
                try:
                    polygon = shape(json.loads(factory.create_multipolygon(area)))
                    west, south, east, north = polygon.bounds
                    area_km2 = polygon.area * 12320 * math.cos(math.radians((north + south) / 2))
                    if area_km2 < minimum_area or not polygon.is_valid:
                        continue
                    # Adjacent river sections must retain the same shared shore and
                    # cross-section vertices. Simplifying each feature separately can
                    # turn a wide shared edge into a single touching point.
                    simplified = polygon if simplification == 0 else polygon.simplify(simplification, preserve_topology=True)
                except (RuntimeError, ValueError, GEOSException):
                    continue
                row = {"bounds": simplified.bounds, "km2": round(area_km2, 5), "geometry": mapping(simplified)}
                file.write(json.dumps(row, separators=(",", ":")) + "\n")
                area_count += 1
        if not area_count:
            raise ValueError("No water polygons were extracted")
        output.replace(target)
        target.with_suffix(".metadata.json").write_text(json.dumps({
            "source": source.name, "sourceBytes": source.stat().st_size,
            "polygons": area_count, "minimumKm2": minimum_area,
            "simplificationDegrees": simplification,
        }, indent=2) + "\n", encoding="utf-8")
        print(f"Exported {area_count} OSM water polygons to {target}", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pbf", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--min-km2", type=float, default=0.03)
    parser.add_argument("--simplify-degrees", type=float, default=0,
                        help="Default 0 retains shared river boundaries for routing")
    args = parser.parse_args()
    if not math.isfinite(args.min_km2) or args.min_km2 <= 0:
        parser.error("--min-km2 must be positive")
    if not math.isfinite(args.simplify_degrees) or not 0 <= args.simplify_degrees <= 0.001:
        parser.error("--simplify-degrees must be between 0 and 0.001")
    extract(args.pbf, args.output, args.min_km2, args.simplify_degrees)
