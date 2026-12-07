"""Reproduce long-distance and multimodal search limits against the live API."""
import argparse
import json
import time
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import Request, urlopen


def cases():
    def road(ids, objective="FASTEST", alternatives=1):
        return {"modes": ["ROAD"], "stops": [{"nodeId": "city-" + id} for id in ids],
                "objective": objective, "alternatives": alternatives}
    yield "user-beijing-shanghai-hangzhou-avoid-highways", {
        "modes": ["ROAD"], "stops": [{"lon":116.288514,"lat":39.952432},
                                     {"lon":121.453857,"lat":31.220305},
                                     {"lon":120.338670,"lat":30.179720}],
        "constraints": {"avoidHighways": True}, "objective": "FASTEST", "alternatives": 1}
    yield "road-beijing-shanghai-fast", road(["beijing", "shanghai"])
    yield "road-beijing-shanghai-short", road(["beijing", "shanghai"], "SHORTEST")
    yield "road-urumqi-shanghai-fast", road(["urumqi", "shanghai"])
    yield "road-urumqi-shanghai-short", road(["urumqi", "shanghai"], "SHORTEST")
    yield "road-harbin-guangzhou-fast", road(["harbin", "guangzhou"])
    yield "road-four-stops", road(["beijing", "shanghai", "wuhan", "kunming"])
    yield "road-long-alternatives", road(["beijing", "guangzhou"], alternatives=3)
    yield "mixed-auto-long", {**road(["beijing", "guangzhou"]), "modes": ["ROAD", "RAIL", "AIR"]}
    yield "mixed-auto-long-alternatives", {**road(["beijing", "guangzhou"], alternatives=3), "modes": ["ROAD", "RAIL", "AIR"]}
    yield "water-shanghai-qingdao", {"modes": ["WATER"], "stops": [{"lon":122.3,"lat":31.5},{"lon":121,"lat":36.1}]}
    yield "water-shanghai-south", {"modes": ["WATER"], "stops": [{"lon":122.3,"lat":31.5},{"lon":114.2,"lat":21.9}]}


def run(args):
    results = []
    for name, payload in cases():
        if args.case and name not in args.case:
            continue
        start = time.monotonic()
        request = Request(args.base_url.rstrip("/") + "/api/routes", data=json.dumps(payload).encode(),
                          headers={"Content-Type": "application/json"})
        try:
            response = urlopen(request, timeout=65)
        except HTTPError as error:
            response = error
        with response:
            data = json.load(response)
            row = {"name": name, "request": payload, "status": response.status,
                   "ms": round((time.monotonic() - start) * 1000), "visited": data.get("visitedStates"),
                   "routes": [{"metrics": route["metrics"], "modes": [s["mode"] for s in route["segments"]],
                               "geometryPoints": sum(len(s["geometry"]) for s in route["segments"])}
                              for route in data.get("routes", [])],
                   "warnings": data.get("warnings"), "error": data.get("message"), "code": data.get("code")}
        results.append(row)
        args.report.parent.mkdir(parents=True, exist_ok=True)
        args.report.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
        print(json.dumps({k: v for k,v in row.items() if k != "request"}, ensure_ascii=True), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:18080")
    parser.add_argument("--report", type=Path, required=True)
    parser.add_argument("--case", action="append")
    run(parser.parse_args())
