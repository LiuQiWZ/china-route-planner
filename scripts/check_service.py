"""Exercise deployed routing modes, coastal routes, restrictions and map assets."""
import argparse
import gzip
import json
import re
import time
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def request(base, path, payload=None):
    started = time.monotonic()
    body = None if payload is None else json.dumps(payload).encode()
    req = Request(base + path, data=body, headers={"Content-Type": "application/json"})
    try:
        response = urlopen(req, timeout=45)
    except HTTPError as error:
        response = error
    with response:
        data = response.read()
        status = response.status
    return status, data, round((time.monotonic() - started) * 1000)


def coordinates(points):
    return [{"lon": lon, "lat": lat} for lon, lat in points]


def check_geometry(results, root):
    from shapely import STRtree, union_all
    from shapely.geometry import LineString, box, shape

    lines = []
    for row in results:
        if row["status"] != 200 or row["modes"] != ["WATER"]:
            continue
        for segment in row["data"]["routes"][0]["segments"]:
            if any(f["kind"] == "WATER_AREA" for f in segment.get("features", [])):
                points = [(p["lon"], p["lat"]) for p in segment["geometry"]]
                lines.append((row["name"], LineString(points)))
    envelopes = [box(*line.bounds).buffer(.000001) for _, line in lines]
    selected = []
    for path in (root / "staticFile/network/ocean-areas-osm.ndjson.gz", root / "staticFile/network/water-areas-full.ndjson.gz"):
        count = 0
        with gzip.open(path, "rt", encoding="utf-8") as source:
            for record in source:
                row = json.loads(record)
                count += 1
                if any(envelope.intersects(box(*row["bounds"])) for envelope in envelopes):
                    polygon = shape(row["geometry"])
                    if not polygon.is_valid:
                        raise AssertionError(f"Invalid source polygon in {path}:{count}")
                    selected.append(polygon)
        print(f"Read {count} water polygons from {path.name}", flush=True)
    index = STRtree(selected)
    for name, line in lines:
        nearby = [selected[int(i)] for i in index.query(line)]
        remaining = line.difference(union_all(nearby))
        if not remaining.is_empty and remaining.length > 1e-10:
            raise AssertionError(f"Route left the loaded water surface: {name} ({remaining.length} degrees)")
    return len(lines)


def run(args):
    base = args.base_url.rstrip("/")
    status, raw, _ = request(base, "/api/config")
    assert status == 200
    config = json.loads(raw)
    assert config["search"]["openWater"]
    cases = [
        ("Bohai direct", [(118.3,38.8),(121.2,38.5)], {}),
        ("Shandong peninsula", [(121.4,37.8),(120.6,35.9)], {}),
        ("Hainan island", [(111,19.8),(109.4,18.1)], {}),
        ("Taihu lake", [(120.2,31.1),(120.3,31)], {}),
        ("Qiongzhou strait", [(110.2,20.1),(110.3,20.25)], {}),
        ("Xiamen coast", [(118.2,24.4),(118.75,24.7)], {}),
        ("Huangpu screenshot", [(121.515948,31.367669),(121.468024,31.182539)], {}),
        ("Hard avoidance", [(120,38.3),(121,38.3)], {"avoidAreas": [{"modes": ["WATER"], "policy": "BLOCK",
            "rings": [[[120.4,38.1],[120.6,38.1],[120.6,38.5],[120.4,38.5]]]}]}),
        ("Water waypoints", [(120,38),(120.5,38.3),(121,38)], {}),
    ]
    plans = [(name, {"modes": ["WATER"], "stops": coordinates(points), **extra}, 200)
             for name, points, extra in cases]
    plans.append(("Mixed screenshot", {"modes": ["ROAD", "RAIL", "AIR"], "legModes": ["AIR", "ROAD"],
        "stops": [{"lon":112.934866,"lat":40.521347,"modes":["ROAD"]},
                  {"lon":108.025170,"lat":34.588839,"modes":["AIR"]},
                  {"lon":113.432051,"lat":24.471480,"modes":["ROAD"]}]}, 200))
    for mode in ("ROAD", "RAIL", "AIR", "WATER"):
        stops = config["roadExample"] if mode == "ROAD" else config["modeExamples"][mode]
        plans.append((mode + " configured example", {"modes": [mode], "stops": [{"nodeId": s["id"]} for s in stops]}, 200))
    plans.extend([
        ("Reject inland land point", {"modes": ["WATER"], "stops": coordinates([(112,37.2),(120,38)])}, 422),
        ("Reject unknown draft", {"modes": ["WATER"], "stops": coordinates([(120,38),(120.2,38)]),
            "constraints": {"draftM": 8, "requireKnownLimits": True}}, 422),
    ])
    results = []
    for name, payload, expected in plans:
        status, raw, ms = request(base, "/api/routes", payload)
        data = json.loads(raw)
        row = {"name": name, "modes": payload["modes"], "request": payload, "status": status, "expected": expected, "ms": ms, "data": data}
        results.append(row)
        if name == "Mixed screenshot" and status == 200:
            final = [s["mode"] for s in data["routes"][0]["segments"] if s["leg"] == 2 and s["mode"] != "TRANSFER"]
            assert final and set(final) == {"ROAD"}, f"Last leg must be road: {final}"
        print(json.dumps({"name": name, "status": status, "ms": ms,
                          "km": data.get("routes", [{}])[0].get("metrics", {}).get("km"),
                          "visited": data.get("visitedStates"), "error": data.get("message")}), flush=True)
    status, raw, _ = request(base, "/")
    assert status == 200 and b'<div id="app">' in raw
    for asset in re.findall(r'(?:src|href)="(/assets/[^\"]+)"', raw.decode()):
        assert request(base, asset)[0] == 200
    status, raw, _ = request(base, "/api/map/water-areas?west=110.1&south=20.05&east=110.4&north=20.3")
    assert status == 200 and json.loads(raw)["features"]
    assert request(base, "/api/map/tiles/5/26/12.png")[0] == 200
    report = {"baseUrl": base, "network": config["network"], "results": results}
    if args.verify_geometry:
        report["waterSegmentsVerified"] = check_geometry(results, Path(__file__).resolve().parent.parent)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    failures = [r for r in results if r["status"] != r["expected"]]
    assert not failures, json.dumps(failures, ensure_ascii=False)
    print(f"Passed {len(results)} routing checks plus map/assets; report: {args.report}", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:18080")
    parser.add_argument("--report", type=Path, default=Path("dist/service-validation.json"))
    parser.add_argument("--verify-geometry", action="store_true", help="Also verify water paths with Shapely against local water polygons")
    run(parser.parse_args())
