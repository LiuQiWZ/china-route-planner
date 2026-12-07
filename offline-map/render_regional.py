"""Render complete raster XYZ tiles from a local OSM index and Natural Earth."""

import argparse
from collections import defaultdict
from concurrent.futures import ProcessPoolExecutor
import json
import math
from pathlib import Path
import sqlite3
import struct

from PIL import Image, ImageDraw, ImageFont
from shapely import box, transform
from shapely.geometry import shape

from build_tiles import source, paths
from index_osm import mercator

SIZE = 256
BLOCK = 8
GUTTER = 48
LAND, WATER = "#f7f5ee", "#c8e2ef"
NATIONAL = (72.5, 3.0, 136.5, 54.5)
PROVINCES = {"Beijing Municipality", "Shanxi Province"}
LAYERS = (
    (1, "#c8e2ef"), (2, "#dcead5"), (5, "#dfd4c7"),
)
ROAD_COLOR = {1: "#edaa75", 2: "#f0c282", 3: "#ffdc99", 4: "#f9e6b8", 5: "#fef1d0", 6: "#fffdf8", 7: "#fcfbf5"}
ROAD_CASING = {1: "#bb8f6c", 2: "#c0a176", 3: "#ccb18a", 4: "#d4bd9b", 5: "#d8ccb6", 6: "#d7d0c3", 7: "#e4e0d6"}
QUERY = """SELECT f.layer,f.rank,f.flags,f.label,f.coords
    FROM extent e CROSS JOIN features f ON f.id=e.id
    WHERE e.east >= ? AND e.west <= ? AND e.bottom >= ? AND e.top <= ? AND f.minzoom <= ?"""
CONTEXT = {}


def projected(point):
    return [mercator(x, y) for x, y in point]


def bounds_for(extent, n):
    w, s, e, north = extent
    x1, y1 = mercator(w, north)
    x2, y2 = mercator(e, s)
    return int(x1*n), int(y1*n), int(x2*n), int(y2*n)


def choose_tiles(boundaries, existing, low, high):
    doc = json.loads(boundaries.read_text(encoding="utf-8"))
    regions = [shape(f["geometry"]) for f in doc["features"]
               if f["properties"]["shapeName"] in PROVINCES]
    if len(regions) != len(PROVINCES):
        raise ValueError("Missing Beijing or Shanxi ADM1 geometry")
    groups = defaultdict(set)
    for z in range(low, high + 1):
        n = 1 << z
        if z <= 8:
            x1,y1,x2,y2 = bounds_for(NATIONAL,n)
            for x in range(x1, x2 + 1):
                for y in range(y1, y2 + 1):
                    groups[z,x//BLOCK,y//BLOCK].add((x,y))
            continue
        for region in regions:
            extent = transform(region, projected)
            candidates = set()
            x1, y1, x2, y2 = bounds_for(region.bounds, n)
            for x in range(x1, x2 + 1):
                for y in range(y1, y2 + 1):
                    if extent.intersects(box(x/n,y/n,(x+1)/n,(y+1)/n)):
                        candidates.add((x, y))
            # Render one extra tile at province boundaries to reduce resolution changes on screen.
            for x,y in candidates:
                for dx in (-1,0,1):
                    for dy in (-1,0,1):
                        key = x+dx, y+dy
                        groups[z,key[0]//BLOCK,key[1]//BLOCK].add(key)
        if existing is not None:
            for f in (existing / str(z)).glob("*/*.png"):
                x,y = int(f.parent.name),int(f.stem)
                groups[z,x//BLOCK,y//BLOCK].add((x,y))
    return groups


def initialize(index, cache, out, font_file, bold_file):
    db = sqlite3.connect(index.as_uri() + "?mode=ro", uri=True)
    db.execute("PRAGMA cache_size=-10000")
    CONTEXT.update(db=db,out=out,fonts={},font_file=font_file,bold_file=bold_file,
                   physical={kind:paths(source(cache,kind),kind!="rivers")
                             for kind in ("land","lakes","rivers")})


def font(size, bold=False):
    key = size, bold
    fonts = CONTEXT["fonts"]
    if key not in fonts:
        fonts[key] = ImageFont.truetype(str(CONTEXT["bold_file"] if bold else CONTEXT["font_file"]), size)
    return fonts[key]


def width(rank, z):
    if z <= 8:
        return 2 if rank == 1 else 1
    if z <= 11:
        return (0, 3, 3, 2, 2, 1, 1, 1)[rank]
    return (0, 5, 5, 4, 3, 3, 2, 1)[rank] + int(z == 14 and rank <= 4)


def label(canvas, occupied, x, y, name, face, color, anchor, halo=2):
    text_box = canvas.textbbox((x,y),name,font=face,anchor=anchor,stroke_width=halo)
    left, top, right, bottom = text_box
    cells = [(i,j) for i in range(left//48,right//48+1) for j in range(top//48,bottom//48+1)]
    if any(a < right and c > left and b < bottom and d > top
           for cell in cells for a,b,c,d in occupied[cell]):
        return False
    for cell in cells:
        occupied[cell].append(text_box)
    canvas.text((x,y),name,font=face,anchor=anchor,fill=color,stroke_width=halo,stroke_fill="#faf8f2")
    return True


def render(job):
    (z, bx, by), selected = job
    span = SIZE * (1 << z)
    x0 = min(x for x,y in selected) * SIZE - GUTTER
    y0 = min(y for x,y in selected) * SIZE - GUTTER
    w = (max(x for x,y in selected) + 1) * SIZE + GUTTER - x0
    h = (max(y for x,y in selected) + 1) * SIZE + GUTTER - y0
    bounds = x0/span,y0/span,(x0+w)/span,(y0+h)/span

    def pixel(point):
        return round(point[0]*span-x0),round(point[1]*span-y0)

    image = Image.new("RGB",(w,h),WATER)
    canvas = ImageDraw.Draw(image)
    for kind, records in CONTEXT["physical"].items():
        for (left,top,right,bottom), hole, xy in records:
            if right < bounds[0] or left > bounds[2] or bottom < bounds[1] or top > bounds[3]:
                continue
            pp = [pixel(point) for point in xy]
            if kind == "rivers":
                canvas.line(pp,fill="#b0d7e6",width=1 if z<=9 else 2)
            else:
                water = (kind == "lakes") != hole
                canvas.polygon(pp,fill=WATER if water else LAND)

    db = CONTEXT["db"]
    records = defaultdict(list)
    for layer,rank,flags,name,blob in db.execute(QUERY, (bounds[0],bounds[2],bounds[1],bounds[3],z)):
        pts = [pixel(pt) for pt in struct.iter_unpack("<ff",blob)]
        records[layer].append((rank,flags,name,pts))

    for layer,color in LAYERS:
        for rank,flags,name,pts in records[layer]:
            canvas.polygon(pts,fill=color)
    for rank,flags,name,pts in records[3]:
        canvas.line(pts,fill="#a2d1e4",width=1 if rank==2 else 2+(z>=13))
    for rank,flags,name,pts in records[8]:
        canvas.line(pts,fill="#a8a4a6",width=1 if rank==2 else 2)

    roads = sorted(records[9],key=lambda entry:(-entry[0],-entry[1]))
    for rank,flags,name,pts in roads:
        line_width = width(rank,z)
        if z >= 10:
            canvas.line(pts,fill=ROAD_CASING[rank],width=line_width+2,joint="curve")
        canvas.line(pts,fill=ROAD_COLOR[rank],width=line_width,joint="curve")

    occupied = defaultdict(list)
    for rank,flags,name,pts in sorted(records[10],key=lambda entry:(entry[0],entry[2])):
        x,y = pts[0]
        if x < 0 or y < 0 or x >= w or y >= h:
            continue
        if label(canvas,occupied,x,y-4,name,font(13 if rank<=2 else 11,rank==1),"#344b5e","mb"):
            canvas.ellipse((x-2,y-2,x+2,y+2),fill="#5a7181")
    if z >= 12:
        drawn = defaultdict(list)
        for rank,flags,name,pts in reversed(roads):
            if flags or not name or len(name)>20 or rank > (6 if z==14 else 3):
                continue
            x,y = pts[len(pts)//2]
            if not (20<x<w-20 and 12<y<h-12):
                continue
            if sum(math.hypot(a-c,b-d) for (a,b),(c,d) in zip(pts,pts[1:])) < 55:
                continue
            if any((x-a)**2+(y-b)**2 < 175**2 for a,b in drawn[name]):
                continue
            if label(canvas,occupied,x,y,name,font(10),"#746050","mm",1):
                drawn[name].append((x,y))
    for x,y in sorted(selected):
        dx,dy = x*SIZE-x0,y*SIZE-y0
        directory = CONTEXT["out"] / str(z) / str(x)
        directory.mkdir(parents=True,exist_ok=True)
        tile = image.crop((dx,dy,dx+SIZE,dy+SIZE)).quantize(colors=96)
        tile.save(directory / f"{y}.png", compress_level=3)
    return len(selected)


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument("--index",type=Path,required=True)
    p.add_argument("--boundaries",type=Path,required=True)
    p.add_argument("--cache",type=Path,required=True)
    p.add_argument("--output",type=Path,required=True)
    p.add_argument("--font",type=Path,required=True)
    p.add_argument("--bold",type=Path)
    p.add_argument("--existing",type=Path)
    p.add_argument("--workers",type=int,default=8)
    p.add_argument("--min-zoom",type=int,default=0)
    p.add_argument("--max-zoom",type=int,default=14)
    p.add_argument("--sample",action="store_true",help="render one Beijing and one Shanxi tile at Z14")
    args=p.parse_args()
    args.cache.mkdir(parents=True,exist_ok=True)
    for kind in ("land","lakes","rivers"):
        source(args.cache,kind)
    jobs=choose_tiles(args.boundaries,args.existing,args.min_zoom,args.max_zoom)
    if args.sample:
        jobs={}
        for lon,lat in [(116.397,39.916),(112.56,37.87),(115.45,39.44)]:
            u,v=mercator(lon,lat)
            x,y=int(u*2**14),int(v*2**14)
            jobs[14,x//BLOCK,y//BLOCK] = {(x,y)}
    init=(args.index.resolve(),args.cache,args.output,args.font,args.bold or args.font)
    with ProcessPoolExecutor(max_workers=args.workers,initializer=initialize,initargs=init) as pool:
        for z in sorted({key[0] for key in jobs}):
            work=[(key,selected) for key,selected in sorted(jobs.items()) if key[0]==z]
            print(f"Z{z}: rendering {sum(len(s) for k,s in work):,} tiles in {len(work)} batches",flush=True)
            total=0
            for i,count in enumerate(pool.map(render,work),1):
                total+=count
                if i%40==0 or i==len(work):
                    print(f"Z{z}: {total:,} tiles ({i}/{len(work)} batches)",flush=True)


if __name__ == "__main__":
    main()
