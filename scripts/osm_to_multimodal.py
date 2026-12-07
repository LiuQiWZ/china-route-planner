
"""Build local rail, water, airport, transfer and place data from an OSM extract."""
import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass, replace
import gzip
from itertools import combinations
import json
import math
from pathlib import Path
import re
from tempfile import TemporaryDirectory

import osmium


YES = {"yes", "designated", "permissive", "official"}
NO = {"no", "private"}
PLACE = {"city", "town", "village", "hamlet", "suburb"}
WATER = {"river", "canal", "fairway"}
OBSTRUCTIONS = {"dam", "weir", "waterfall"}
# Speed (km/h), cost (CNY/km), carbon (kg/km) and risk per kilometre.
DEFAULT_RATES = {"RAIL": (100, .55, .055, .004), "AIR": (780, 1.2, .23, .003),
                 "WATER": (25, .35, .085, .015), "TRANSFER": (5, 0, 0, .005)}
JUNCTION_SPACING_KM = 2


def km(a, b):
    lon1, lat1, lon2, lat2 = map(math.radians, (*a, *b))
    h = math.sin((lat2 - lat1) / 2) ** 2
    h += math.cos(lat1) * math.cos(lat2) * math.sin((lon2 - lon1) / 2) ** 2
    return 6371.0088 * 2 * math.asin(min(1, math.sqrt(h)))


def positive(value, unit):
    if value is None:
        return None
    matches = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*(m|t|cm|ft|kg|metres?)?\s*", value)
    if matches is None:
        feet = re.fullmatch(r"\s*(\d+)'\s*(\d+(?:\.\d+)?)\"?\s*", value)
        return (float(feet[1]) * .3048 + float(feet[2]) * .0254) if feet and unit == "m" else None
    number = float(matches[1])
    factors = {"m": {None: 1, "m": 1, "metre": 1, "metres": 1, "cm": .01, "ft": .3048},
               "t": {None: 1, "t": 1, "kg": .001}}
    return number * factors[unit][matches[2]] if number > 0 and matches[2] in factors[unit] else None


def named(t):
    return (t.get("name:zh") or t.get("name:zh-Hans") or t.get("name") or "").strip()


def facility(t):
    if t.get("access") in NO:
        return None
    if t.get("railway") in {"station", "halt"} and t.get("station") not in {"subway", "light_rail", "tram"}:
        return "RAIL"
    if t.get("aeroway") == "aerodrome" and re.fullmatch("[A-Z]{3}", t.get("iata", "")):
        if t.get("aerodrome:type") not in {"military", "private"}:
            return "AIR"
    if (t.get("amenity") == "ferry_terminal" or t.get("harbour") in YES
            or t.get("seamark:type") == "harbour" or t.get("industrial") == "port"):
        return "WATER"
    return None


def water_ferry(tags):
    return (tags.get("highway") in (None, "no") and tags.get("railway") in (None, "no")
            and tags.get("building") in (None, "no") and tags.get("man_made") not in {"pier", "breakwater"}
            and tags.get("natural") != "coastline" and tags.get("area") != "yes")


def mode_for(t, water_policy, ferry):
    if t.get("railway") in {"rail", "narrow_gauge"} and t.get("usage") != "military":
        return "RAIL"
    if not water_ferry(t) or t.get("tunnel") in {"culvert", "flooded"}:
        return None
    if ferry or t.get("route") == "ferry":
        return "WATER"
    if t.get("waterway") not in WATER:
        return None
    permitted = t.get("boat") in YES or t.get("ship") in YES or t.get("motorboat") in YES
    if t.get("waterway") == "fairway" or permitted or water_policy == "mapped":
        if permitted or not (t.get("boat") in NO or t.get("ship") in NO or t.get("motorboat") in NO):
            return "WATER"
    return None


def way_limits(t, mode):
    tags = []
    if t.get("bridge") not in (None, "no"):
        tags.append("BRIDGE")
    if t.get("tunnel") not in (None, "no"):
        tags.append("TUNNEL")
    if t.get("lock") in YES:
        tags.append("LOCK")
    if mode == "WATER":
        if t.get("waterway") == "fairway" or any(t.get(key) in YES for key in ("ship", "boat", "motorboat")):
            tags.append("NAVIGABLE_WATER")
        else:
            tags.append("NAVIGABILITY_UNKNOWN")
    limits = {}
    keys = {"heightM": ("m", ("maxheight", "maxheight:physical")),
            "widthM": ("m", ("maxwidth", "maxwidth:physical")),
            "lengthM": ("m", ("maxlength",)), "weightT": ("t", ("maxweight",)),
            "axleT": ("t", ("maxaxleload",))}
    if mode == "WATER":
        keys["draftM"] = ("m", ("maxdraught", "maxdraft"))
    for key, (unit, options) in keys.items():
        values = [value for tag in options if (value := positive(t.get(tag), unit)) is not None]
        if values:
            limits[key] = min(values)
    return tags, limits


@dataclass
class Way:
    id: int
    refs: list
    direction: str
    edge_class: str
    tags: list
    limits: dict


@dataclass
class Site:
    id: str
    mode: str
    name: str
    loc: tuple
    code: str = ""


class SitesByLocation:
    def __init__(self):
        self.cells = defaultdict(list)

    def add(self, key, point):
        self.cells[math.floor(point[0] * 20), math.floor(point[1] * 20)].append((key, point))

    def within(self, point, radius):
        dy = radius / 110.5
        dx = dy / max(.01, math.cos(math.radians(abs(point[1]) + dy)))
        for x in range(math.floor((point[0] - dx) * 20), math.floor((point[0] + dx) * 20) + 1):
            for y in range(math.floor((point[1] - dy) * 20), math.floor((point[1] + dy) * 20) + 1):
                for key, candidate in self.cells.get((x, y), ()):
                    distance = km(point, candidate)
                    if distance <= radius:
                        yield distance, key


def point(n):
    return round(n.location.lon, 7), round(n.location.lat, 7)


def relation_tags(path):
    voyages = {}
    properties = {}
    processor = osmium.FileProcessor(path, osmium.osm.RELATION)
    processor.with_filter(osmium.filter.KeyFilter("route", "aeroway", "railway", "harbour", "seamark:type", "industrial"))
    for relation in processor:
        mode = facility(relation.tags)
        name = named(relation.tags)
        for member in relation.members:
            if member.type != "w":
                continue
            if relation.tags.get("route") == "ferry" and member.role in ("", "forward", "backward"):
                direction = relation.tags.get("oneway", "")
                voyages[member.ref] = "-1" if member.role == "backward" and direction in YES else direction
            if mode and member.role in ("outer", ""):
                properties.setdefault(member.ref, (relation.id, mode, name, relation.tags.get("iata", "")))
                break
    return voyages, properties


def collect(path, policy, voyages, properties):
    ways = {mode: [] for mode in ("RAIL", "WATER")}
    sites = []
    area_sites = []
    places = []
    obstructions = set()
    locks = {}
    processor = osmium.FileProcessor(path, osmium.osm.NODE | osmium.osm.WAY)
    processor.with_filter(osmium.filter.KeyFilter(
        "railway", "aeroway", "harbour", "seamark:type", "amenity", "place", "waterway", "route", "lock", "industrial"))
    for obj in processor:
        t = obj.tags
        if obj.is_node():
            if not obj.location.valid():
                continue
            if t.get("waterway") == "lock_gate" or t.get("lock") in YES:
                locks[obj.id] = way_limits(t, "WATER")[1]
            elif t.get("waterway") in OBSTRUCTIONS:
                obstructions.add(obj.id)
            name = named(t)
            if t.get("place") in PLACE and name:
                aliases = " ".join(dict.fromkeys(filter(None, (t.get("name:en"), t.get("alt_name"), t.get("name")))))
                places.append({"type": "Feature", "properties": {"id": f"osm-place-n{obj.id}", "name": name,
                               "aliases": aliases}, "geometry": {"type": "Point", "coordinates": point(obj)}})
            if transport := facility(t):
                code = t.get("iata", "")
                label = name or code
                if label:
                    sites.append(Site(f"osm-{transport.lower()}-station-n{obj.id}", transport, label, point(obj), code))
            continue

        ferry = obj.id in voyages or t.get("route") == "ferry"
        transport = mode_for(t, policy, ferry)
        station = facility(t)
        relation = properties.get(obj.id)
        if not (transport or station or relation):
            continue
        refs = [node.ref for node in obj.nodes]
        if transport and len(refs) >= 2 and t.get("access") not in NO:
            tags, limits = way_limits(t, transport)
            ferry = ferry and transport == "WATER" and water_ferry(t)
            if ferry:
                tags = [tag for tag in tags if tag != "NAVIGABILITY_UNKNOWN"] + ["FERRY"]
            oneway = t.get("oneway", voyages.get(obj.id, ""))
            ways[transport].append(Way(obj.id, refs, oneway, "ferry" if ferry else
                                       t.get("railway" if transport == "RAIL" else "waterway", "waterway"), tags, limits))
        if station:
            code = t.get("iata", "")
            area_sites.append((f"w{obj.id}", station, named(t) or code, code, refs))
        elif relation:
            rel_id, station, name, code = relation
            area_sites.append((f"r{rel_id}", station, name or code, code, refs))

    # A way in a ferry relation can be untagged and missed by the key prefilter.
    seen = {way.id for way in ways["WATER"]}
    remaining = set(voyages).difference(seen)
    remaining.update(properties)
    if remaining:
        unmatched = osmium.FileProcessor(path, osmium.osm.WAY)
        unmatched.with_filter(osmium.filter.IdFilter(remaining))
        for obj in unmatched:
            refs = [node.ref for node in obj.nodes]
            if (obj.id in voyages and obj.id not in seen and len(refs) >= 2
                    and obj.tags.get("access") not in NO and mode_for(obj.tags, policy, True) == "WATER"):
                tags, limits = way_limits(obj.tags, "WATER")
                tags = [tag for tag in tags if tag != "NAVIGABILITY_UNKNOWN"] + ["FERRY"]
                ways["WATER"].append(Way(obj.id, refs, obj.tags.get("oneway", voyages[obj.id]), "ferry", tags, limits))
            if obj.id in properties:
                rel_id, station, name, code = properties[obj.id]
                area_sites.append((f"r{rel_id}", station, name or code, code, refs))
    return ways, sites, area_sites, places, obstructions, locks


def needed_locations(path, ways, area_sites):
    needed = {ref for group in ways.values() for way in group for ref in way.refs}
    needed.update(ref for _, _, _, _, refs in area_sites for ref in refs)
    processor = osmium.FileProcessor(path, osmium.osm.NODE)
    processor.with_filter(osmium.filter.IdFilter(needed))
    return {obj.id: point(obj) for obj in processor if obj.location.valid()}


def area_centers(area_sites, locations):
    for key, mode, name, code, refs in area_sites:
        coords = [locations[ref] for ref in refs if ref in locations]
        if not coords or not name:
            continue
        longitude, latitude = zip(*coords)
        center = (round((min(longitude) + max(longitude)) / 2, 7), round((min(latitude) + max(latitude)) / 2, 7))
        yield Site(f"osm-{mode.lower()}-station-{key}", mode, name, center, code)


def unique_sites(sites):
    occupied = defaultdict(SitesByLocation)
    seen = set()
    unique = []
    for site in sorted(sites, key=lambda site: (site.mode, site.id)):
        identity = site.mode, site.code or site.name
        if site.id in seen or list(occupied[identity].within(site.loc, 2 if site.mode == "AIR" else .5)):
            continue
        seen.add(site.id)
        occupied[identity].add(site.id, site.loc)
        unique.append(site)
    return unique


def row(stream, data):
    stream.write(json.dumps(data, ensure_ascii=False, separators=(",", ":")) + "\n")


def node(stream, node_id, mode, position, name=""):
    row(stream, {"type": "node", "id": node_id, "name": name, "mode": mode, "lon": position[0], "lat": position[1]})


def edge(stream, edge_id, start, end, mode, shape, rate, bidirectional=True, edge_class="", tags=(), limits=None):
    distance = sum(km(a, b) for a, b in zip(shape, shape[1:]))
    if start == end or distance == 0 and mode != "TRANSFER" and "STATION_LINK" not in tags:
        return False
    speed, price, carbon, risk = rate
    dock = "WATER_DOCK" in tags
    if not dock and mode != "TRANSFER":
        distance = max(distance, .000001)
    fields = {"type": "edge", "id": edge_id, "from": start, "to": end, "mode": mode, "bidirectional": bidirectional,
              "edgeClass": edge_class, "tags": tags, "km": round(distance, 6),
              "minutes": 0 if dock else max(.01, round(distance * 60 / speed, 6)),
              "price": round(distance * price, 6), "carbonKg": round(distance * carbon, 6), "risk": round(distance * risk, 6)}
    if len(shape) > 2:
        fields["geometry"] = shape
    if limits:
        fields["limits"] = limits
    row(stream, fields)
    return True


def parts(refs, locations):
    part = []
    for ref in refs:
        if ref not in locations:
            if len(part) >= 2:
                yield part
            part = []
        elif not part or ref != part[-1]:
            part.append(ref)
    if len(part) >= 2:
        yield part


def build_linear(stream, ways, sites, locations, mode, obstructions, locks, radius, rate):
    occurrences = Counter(ref for way in ways for ref in way.refs if ref in locations)
    station_refs = {}
    if sites:
        track = SitesByLocation()
        for ref in occurrences:
            if ref not in obstructions:
                track.add(ref, locations[ref])
        for site in sites:
            matches = list(track.within(site.loc, radius))
            if matches:
                station_refs[site.id] = min(matches)[1]
        del track
    splits = set(station_refs.values())
    spacing = 0.35 if mode == "WATER" else JUNCTION_SPACING_KM
    emitted = set()

    def junction(ref, suffix=""):
        node_id = f"osm-{mode.lower()}-n{ref}{suffix}"
        if node_id not in emitted:
            node(stream, node_id, mode, locations[ref])
            emitted.add(node_id)
        return node_id

    edge_count = 0
    for way in ways:
        for part_index, refs in enumerate(parts(way.refs, locations)):
            first = 0
            accumulated = 0
            midpoint = len(refs) // 2 if refs[0] == refs[-1] else -1
            for index in range(1, len(refs)):
                a, b = refs[index - 1], refs[index]
                accumulated += km(locations[a], locations[b])
                if (index != len(refs) - 1 and index != midpoint and b not in splits
                        and b not in obstructions and occurrences[b] < 2 and accumulated < spacing
                        and index - first < 2000):
                    continue
                a = refs[first]
                head = junction(a, f"-w{way.id}-{part_index}-{first}a" if a in obstructions else "")
                tail = junction(b, f"-w{way.id}-{part_index}-{index}b" if b in obstructions else "")
                shape = [locations[ref] for ref in refs[first:index + 1]]
                reverse = way.direction in ("-1", "reverse")
                if reverse:
                    head, tail, shape = tail, head, shape[::-1]
                labels = way.tags
                limits = way.limits
                gates = [locks[ref] for ref in refs[first:index + 1] if ref in locks]
                if gates:
                    if "LOCK" not in labels:
                        labels = [*labels, "LOCK"]
                    limits = dict(limits)
                    for gate in gates:
                        for label, maximum in gate.items():
                            limits[label] = min(limits.get(label, maximum), maximum)
                if edge(stream, f"osm-{mode.lower()}-w{way.id}-{part_index}-{first}", head, tail, mode,
                        shape, rate, not reverse and way.direction not in YES, way.edge_class, labels, limits):
                    edge_count += 1
                first = index
                accumulated = 0

    attached = []
    for site in sites:
        ref = station_refs.get(site.id)
        node_id = f"osm-{mode.lower()}-n{ref}"
        if node_id not in emitted:
            continue
        if mode == "WATER":
            # A name can label a mapped boarding point, but cannot add a navigable approach across shore.
            site = replace(site, loc=locations[ref])
            labels = ["STATION_LINK", "WATER_DOCK"]
        else:
            labels = ["STATION_LINK"]
        node(stream, site.id, mode, site.loc, site.name)
        if edge(stream, f"{site.id}-link", site.id, node_id, mode, [site.loc, locations[ref]], rate,
                edge_class="station_link", tags=labels):
            edge_count += 1
            attached.append(site)
    return attached, edge_count


def stream_for(directory, mode):
    return gzip.open(directory / (mode.lower() + ".ndjson.gz"), "wt", encoding="utf-8", compresslevel=3, newline="\n")


def build_air(output, airports, rate):
    # IATA identifies a facility even if it is mapped as both a point and an area.
    airports = list({airport.code: airport for airport in reversed(airports)}.values())
    with stream_for(output, "AIR") as stream:
        for airport in airports:
            label = airport.name if airport.name == airport.code else f"{airport.name} ({airport.code})"
            node(stream, airport.id, "AIR", airport.loc, label)
        edges = sum(edge(stream, f"air-direct-{a.code}-{b.code}", a.id, b.id, "AIR", [a.loc, b.loc], rate,
                         edge_class="direct", tags=["DIRECT_AIR"]) for a, b in combinations(airports, 2))
    return airports, edges


def build_transfers(output, sites, radius, rate):
    grid = SitesByLocation()
    by_id = {site.id: site for site in sites}
    for site in sites:
        grid.add(site.id, site.loc)
    with stream_for(output, "TRANSFERS") as stream:
        count = 0
        for site in sites:
            for _, other_id in grid.within(site.loc, radius):
                other = by_id[other_id]
                if site.id < other.id and site.mode != other.mode:
                    count += edge(stream, f"transfer-{site.id}-{other_id}", site.id, other.id, "TRANSFER",
                                  [site.loc, other.loc], rate, edge_class="station_access", tags=["INFERRED_TRANSFER"])
    return count


def write_places(path, places):
    with gzip.open(path, "wt", encoding="utf-8", compresslevel=3) as output:
        json.dump({"type": "FeatureCollection", "features": places}, output, ensure_ascii=False, separators=(",", ":"))


def run(args):
    rates = DEFAULT_RATES | (json.loads(args.rates.read_text(encoding="utf-8")) if args.rates else {})
    for mode, values in rates.items():
        if mode not in DEFAULT_RATES or len(values) != 4 or not all(math.isfinite(v) and v >= 0 for v in values) or values[0] <= 0:
            raise ValueError("rates must contain [positive speed, price, carbon, risk] for a known mode")
    output = args.output
    output.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=output, prefix=".building-") as temp:
        stage = Path(temp)
        voyages, properties = relation_tags(args.pbf)
        print(f"Collected {len(voyages)} ferry ways", flush=True)
        ways, sites, areas, places, obstructions, locks = collect(args.pbf, args.waterways, voyages, properties)
        print(f"Found {len(ways['RAIL'])} railway ways, {len(ways['WATER'])} water ways, {len(places)} named places", flush=True)
        locations = needed_locations(args.pbf, ways, areas)
        sites = unique_sites([*sites, *area_centers(areas, locations)])
        connectors = []
        summary = {"source": args.pbf.name, "waterways": args.waterways, "places": len(places)}
        for mode, radius in (("RAIL", args.rail_station_km), ("WATER", args.water_station_km)):
            with stream_for(stage, mode) as stream:
                result, count = build_linear(stream, ways[mode], [site for site in sites if site.mode == mode],
                                             locations, mode, obstructions if mode == "WATER" else set(),
                                             locks if mode == "WATER" else {}, radius, rates[mode])
            connectors.extend(result)
            summary[mode] = {"stations": len(result), "edges": count}
            print(mode, summary[mode], flush=True)
        airports, count = build_air(stage, [site for site in sites if site.mode == "AIR"], rates["AIR"])
        connectors.extend(airports)
        summary["AIR"] = {"stations": len(airports), "edges": count}
        summary["transfers"] = build_transfers(stage, connectors, args.transfer_km, rates["TRANSFER"])
        write_places(stage / "osm-places.geojson.gz", places)
        (stage / "import-summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        for file in stage.iterdir():
            file.replace(output / file.name)
    print(json.dumps(summary, ensure_ascii=False), flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pbf", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--waterways", choices=("marked", "mapped"), default="marked",
                        help="marked uses ferries, fairways and explicitly navigable lines only")
    parser.add_argument("--rail-station-km", type=float, default=2)
    parser.add_argument("--water-station-km", type=float, default=0.2, help="maximum distance to label an existing waterway node")
    parser.add_argument("--transfer-km", type=float, default=1)
    parser.add_argument("--rates", type=Path, help="JSON mapping mode to [km/h, CNY/km, CO2 kg/km, risk/km]")
    args = parser.parse_args()
    for key in ("rail_station_km", "water_station_km", "transfer_km"):
        if not 0 <= getattr(args, key) <= 30:
            parser.error("station and transfer radii must be between 0 and 30 km")

    if args.water_station_km > 1:
        parser.error("water station labels must be within 1 km of a navigable node")
    run(args)
