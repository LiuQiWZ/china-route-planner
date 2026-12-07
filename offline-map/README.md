# 离线 XYZ 瓦片

路径规划从 `staticFile/tiles/{z}/{x}/{y}.png` 读取 256×256 Web Mercator PNG。全国概览覆盖 Z0–Z8。Z9–Z14 主要覆盖北京和山西。高层级按行政区相交选取瓦片，并额外保留一圈缓冲瓦片。输出保留整张瓦片的图像。行政区外的道路、城市和水系一起渲染。旧瓦片的地址也纳入此次渲染，原始文件备份在 staticFile/tiles-backup-20261114。

瓦片缺失或损坏时，后端使用父瓦片的对应范围。遇到带透明遮罩的瓦片时，后端用父瓦片填补透明部分，保留本级的可见细节。响应头 `X-Map-Tile-Native-Zoom` 标记回退或合成使用的最低层级。当前应用的地图缩放和瓦片接口最高为 Z12。

道路和地点从项目的 OpenStreetMap PBF 本地渲染，陆地、海岸和主要水系使用 Natural Earth。geoBoundaries 的北京和山西边界仅用于挑选瓦片编号。高层级显示取决于原始数据的覆盖。 [OpenStreetMap 版权](https://www.openstreetmap.org/copyright) · [Natural Earth 使用条款](https://www.naturalearthdata.com/about/terms-of-use/) · [geoBoundaries](https://www.geoboundaries.org/)

## 使用

从项目根目录启动。根目录 `application.yml` 配置瓦片目录、显示上限 `max-zoom: 12`、原生瓦片上限 `tile-max-native-zoom: 12` 和本地 PNG 回退 `tile-parent-fallback: true`。

```powershell
java -Xmx12g -jar dist/route-planner.jar
```

打开 [路径规划页面](http://localhost:18080/)。

## 重新渲染

使用 Python 3.10 或更高版本与支持中文的字体。索引读取本地 PBF，渲染脚本首次运行时下载并缓存 Natural Earth 数据。

```powershell
python -m pip install osmium Pillow pyshp shapely
New-Item -ItemType Directory -Force offline-map/work
python offline-map/index_osm.py staticFile/osm/china-261111.osm.pbf offline-map/work/features.sqlite
python offline-map/render_regional.py --index offline-map/work/features.sqlite --boundaries offline-map/beijing-shanxi.geojson --cache offline-map/work/natural-earth --output offline-map/work/staging --existing staticFile/tiles --font 'C:\Windows\Fonts\msyh.ttc'
```

检查临时输出的完整性后，按 `z/x/y.png` 合并到 `staticFile/tiles`。传入 `--existing` 会重新渲染旧高层级覆盖，包括跨界瓦片。省略该参数只生成当前区域的覆盖。
