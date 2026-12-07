import gzip
import json
import tempfile
import unittest
from pathlib import Path

from shapely.geometry import shape
from osm_water_areas import extract


class InlandWaterTest(unittest.TestCase):
    def test_preserves_shared_river_vertices_without_independent_simplification(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            source, target = root / "river.osm", root / "water.ndjson.gz"
            coordinates = [(120,30),(120.01,30),(120.010001,30.005),(120.01,30.01),
                           (120,30.01),(120.02,30),(120.02,30.01)]
            nodes = ''.join(f'<node id="{i}" lon="{x}" lat="{y}"/>' for i,(x,y) in enumerate(coordinates,1))
            ways = ''.join(f'<way id="{i}">' + ''.join(f'<nd ref="{n}"/>' for n in refs)
                           + '<tag k="natural" v="water"/></way>'
                           for i,refs in ((11,[1,2,3,4,5,1]),(12,[2,6,7,4,3,2])))
            source.write_text('<osm version="0.6">' + nodes + ways + '</osm>', encoding="utf-8")
            extract(source, target, .00001)
            with gzip.open(target, "rt", encoding="utf-8") as stream:
                geometries = [shape(json.loads(line)["geometry"]) for line in stream]
            self.assertEqual(len(geometries), 2)
            self.assertGreater(geometries[0].intersection(geometries[1]).length, .009)
            for geometry in geometries:
                self.assertTrue(geometry.boundary.intersects(__import__('shapely').geometry.Point(120.010001,30.005)))
            self.assertEqual(json.loads(target.with_suffix(".metadata.json").read_text())["simplificationDegrees"], 0)


if __name__ == "__main__":
    unittest.main()
