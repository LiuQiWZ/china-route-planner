"""Regression checks for lossless coastal clipping and safe ZIP conversion."""
import argparse
import gzip
import json
import tempfile
import unittest
import zipfile
from pathlib import Path

import shapefile
from shapely import STRtree, union_all
from shapely.geometry import Point, box, shape

from import_osm_ocean import read_archive, run, tile_water


class OceanImportTest(unittest.TestCase):
    def test_preserves_small_island_and_water_channel_across_tile_seam(self):
        sea = [box(120, 30, 121, 31)]
        dry = [box(120.4998, 30.1, 120.5002, 30.4998), box(120.4998, 30.5002, 120.5002, 30.9)]
        wi, li = STRtree(sea), STRtree(dry)
        parts = [p for t in (box(120,30,120.5,31), box(120.5,30,121,31))
                 for p in tile_water(t, sea, wi, dry, li)]
        water = union_all(parts)
        self.assertTrue(water.covers(box(120.49,30.4999,120.51,30.5001)))
        self.assertFalse(water.covers(Point(120.5,30.2)))
        self.assertAlmostEqual(water.area, sea[0].difference(union_all(dry)).area, places=12)
        self.assertTrue(all(p.is_valid for p in parts))

    def test_archive_conversion_produces_valid_ndjson_and_metadata(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            archives = []
            for name, rectangle in (("water", (120,30,121,31)), ("land", (120.4,30.4,120.6,30.6))):
                base = root / name
                with open(base.with_suffix(".shp"), "w+b") as shp, open(base.with_suffix(".shx"), "w+b") as shx, open(base.with_suffix(".dbf"), "w+b") as dbf:
                    with shapefile.Writer(shp=shp, shx=shx, dbf=dbf, shapeType=shapefile.POLYGON) as writer:
                        writer.field("id", "N")
                        west,south,east,north = rectangle
                        writer.poly([[(west,south),(west,north),(east,north),(east,south),(west,south)]])
                        writer.record(1)
                base.with_suffix(".prj").write_text('GEOGCS["GCS_WGS_1984"]')
                archive = base.with_suffix(".zip")
                with zipfile.ZipFile(archive, "w") as target:
                    for suffix in (".shp", ".shx", ".dbf", ".prj"):
                        target.write(base.with_suffix(suffix), "nested/data" + suffix)
                archives.append(archive)
            output = root / "ocean.ndjson.gz"
            run(argparse.Namespace(water=archives[0], land=archives[1], output=output,
                                   bounds=[120,30,121,31], tile_degrees=.25))
            with gzip.open(output, "rt") as source:
                rows = [json.loads(line) for line in source]
            geometry = union_all([shape(row["geometry"]) for row in rows])
            self.assertAlmostEqual(geometry.area, .96, places=10)
            self.assertTrue(all(shape(row["geometry"]).is_valid for row in rows))
            self.assertGreater(len(rows), 1)
            self.assertEqual(json.loads(output.with_suffix(".metadata.json").read_text())["simplificationDegrees"], 0)
            with self.assertRaises(ValueError):
                read_archive(archives[0], [0,0,1,1])


if __name__ == "__main__":
    unittest.main()
