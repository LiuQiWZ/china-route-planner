# 多式联运路径规划

Java / Spring Boot 路径规划服务与 Vue 3 / Leaflet 中文操作台。输入起点、按序途经点和终点后，可以在公路、铁路、航空、水路中选择一种方式，或组合多种方式并沿已定义的接驳边换乘。

项目根目录的 `application.yml` 已接入本地离线瓦片、由 `china-261111.osm.pbf` 建成的全国三维公路图，以及同一 PBF 提取的铁路、水路、机场、站点和地名数据。铁路按轨道连通性规划，水路支持已有航道与水面连通搜索，航空使用机场间直线。估算用时按路段配置计算。仅使用 JAR 内置配置时可运行四种方式的演示。

## 直接运行

使用 JDK 25。项目根目录应含 application.yml、staticFile 和 dist。执行以下命令后访问 [http://localhost:18080](http://localhost:18080/)。

```bash
java -Xms1g -Xmx12g -jar dist/route-planner.jar
```

如需换端口，可设置 PORT 或添加 --server.port。首次启动要导入 PBF、构建空间索引并预处理 Landmarks。后续启动可复用缓存。本机的 32 GB 内存环境使用 12 GB JVM 堆运行。全国数据的堆配置应结合 PBF 大小、缓存类型和并发量选择。

`application.yml` 中的路径以运行目录为基准。独立部署可将 JAR、根目录配置和外部依赖一起放在工作目录。源码包包含配置、地点目录和数据提取脚本。部署时需另行准备离线瓦片、PBF、高程缓存和生成的 `staticFile/network`，也可按下面的步骤重新生成。缓存依赖 PBF 的绝对路径、大小、修改时间和导入参数，跨机器部署通常会重新生成。

```text
application.yml
dist/route-planner.jar
staticFile/
  osm/china-261111.osm.pbf
  tiles/{z}/{x}/{y}.png
  places.geojson
  elevation/cgiar/          # GraphHopper 的高程瓦片和缓存
  network/                  # 按 PBF 生成的路网、接驳、地名和统计
  graph-cache/              # GraphHopper 运行时生成
```

### 页面操作

1. 选择交通方式。打开「允许换乘」后可多选。「分程交通方式」为相邻两点各提供一项设置。三个点对应「起点 → 途经点 1」和「途经点 1 → 终点」。选择自动时由系统组合交通方式。选中车站、机场或码头时，该地点自带接入方式。
2. 通过名称或 ID 查找并选中节点，也可输入 `经度,纬度` 或点击准星后在地图选点。地点候选支持方向键与回车选择。添加途经点后可调整顺序，点击停靠点右侧的反转按钮可反转整段行程。地图选点或确认经纬度后会离线查找附近地名。公路模式显示 250 米内的 OSM 道路名称或编号，以及 30 公里内地点目录中的最近地名。铁路、航空和水路使用各自路网的附近站点。页面会标注与选点的直线距离，规划时仍提交原始坐标。
3. 如需规避区域，在地图上依次点击多边形顶点并完成绘制，或导入 [示例 GeoJSON](examples/avoidance.geojson)。展开区域可调整禁行或加权策略、适用方式和惩罚。
4. 选择优化目标和路线数。展开「高级设置」可避开桥梁和隧道，限制公路最大坡度，设置每百米爬升惩罚，并选择排除限值未知的桥隧或水路。水路可开启「仅走标注通航河段」。
5. 点击「规划路线」，对照推荐和备选路线的距离与用时，展开「高程剖面」查看公路爬升和下降，或展开「沿途设施与限制」查看桥梁、隧道、渡轮、船闸和通航待确认路段。GeoJSON 导出包含路线及已知设施和高程属性。

选择单一方式后可载入对应示例。公路示例为上海 → 嘉兴 → 杭州。演示模式下选择方式后可点「载入示例」换用相应的示例停靠点。多式联运示例从上海公路节点经南京铁路站到重庆航空节点。默认公路示例为上海 → 南京 → 武汉，导入合肥附近的规避区后可观察绕行。

## 源码、开发与打包

| 位置 | 内容 |
| --- | --- |
| `backend/` | Java 25、Spring Boot 4、GraphHopper 11.1、JTS，包含路网加载、空间索引、规划 API 和自动化测试 |
| `frontend/` | Vue 3、Vite、Leaflet，包含停靠点、地图、规避区、参数表单和结果面板 |
| `scripts/` | Windows 与 Linux/macOS 打包脚本、GeoJSON 转换器与 PBF 多方式数据提取器 |
| `examples/` | 公路源数据样例、规避区和 API 请求 |
| `dist/route-planner.jar` | 可执行包，包含编译后的前端和后端 |
| `dist/route-planner-source.zip` | 源码交付包，包含构建脚本、锁文件、示例及本文档 |
| `dist/route-planner-offline-map.zip` | 全国 Z0–Z8 和北京、山西 Z9–Z14 的本地 PNG 瓦片 |

构建使用 JDK 25、Maven 3.9+ 和 Node.js 22.12+（也兼容 Node.js 20.19+ 的 20.x 版本）。首次构建会下载 Maven 和 npm 依赖。

**Windows PowerShell**

```powershell
.\scripts\build.ps1
java -Xms1g -Xmx12g -jar dist/route-planner.jar
```

**Linux / macOS**

```sh
sh scripts/build.sh
java -Xms1g -Xmx12g -jar dist/route-planner.jar
```

脚本通过 `npm ci` 按锁文件安装依赖，构建 Vue，执行 Maven 测试，再通过 `with-frontend` 配置将前端静态文件嵌入 JAR。手动构建时可依次执行 `npm --prefix frontend ci`、`npm --prefix frontend run build`、`mvn -B -f backend/pom.xml -Pwith-frontend clean package`，JAR 位于 `backend/target/route-planner.jar`。

开发时在两个终端分别运行以下命令。Vite 默认将 `/api` 转发到 `http://127.0.0.1:18080`，可用环境变量 `ROUTE_API_TARGET` 修改。Maven 从后端目录启动内置演示时，将代理指向 8080。

```bash
mvn -f backend/pom.xml spring-boot:run
```

```bash
npm --prefix frontend ci
npm --prefix frontend run dev
```

Vite 默认地址为 [http://localhost:5173](http://localhost:5173)。独立部署可用 `npm --prefix frontend run build` 得到 `frontend/dist/`，用 `mvn -f backend/pom.xml clean package` 得到独立 API JAR。静态站所在的反向代理需把同源 `/api/` 转发至 Java 服务。

## 配置与全国数据接入

运行配置集中在项目根目录的 [application.yml](application.yml)。JAR 内另有一份 [内置默认配置](backend/src/main/resources/application.yml)。可额外提供 `config/application-local.yml` 覆盖。路网读取相对于 Java 工作目录，也可使用绝对路径，Windows 路径可写成 `D:/data/...`。

```bash
java -Xms1g -Xmx12g -jar dist/route-planner.jar --spring.config.additional-location=file:./config/application-local.yml
```

| 配置 | 格式与行为 |
| --- | --- |
| `route.graphhopper.osm-path` | 外部原始 OSM PBF 路径。GraphHopper 直接导入 |
| `route.graphhopper.cache-directory`、`storage`、`landmarks-enabled` | GraphHopper 缓存目录、存储方式和长距离加速。缓存按文件路径、大小、修改时间及导入参数区分 |
| `route.graphhopper.snap-search-rings` | GraphHopper 吸附时查找邻近索引网格的上限，默认 40。实际吸附距离还受公路吸附半径限制 |
| `route.graphhopper.places-path`、`extra-places-path`、`example-stop-ids` | 离线地点目录、可选追加目录及公路页面示例。支持 Point GeoJSON 或 gzip，properties 含 id、name 和可选 aliases |
| `route.graphhopper.elevation.*` | `provider` 支持 `noop`、`cgiar`、`srtm`、`hgt`、`srtmgl1`、`gmted`、`multi`、`skadi`。配置缓存目录、下载地址覆盖、双线性插值及高程采样距离 |
| `route.network.road`、`rail`、`air`、`water` | 各方式 UTF-8 NDJSON 文件、gzip 文件或存放分片的目录 |
| `route.network.transfers`、`example-stop-ids` | 显式接驳边及铁路、航空、水路示例 ID |
| `route.search.mixed-station-candidates`、`max-road-connector-km`、`transfer-minutes` | 公路联运每端每种方式最多试几个站、站点到吸附道路的距离上限、基础接驳估算分钟数 |
| `route.network.demo-when-empty` | 全部路网路径为空时默认加载演示。设为 `false` 可启动空数据服务 |
| `route.map.tile-url` | XYZ 栅格瓦片 URL 模板，例如供应商提供的含 `{z}/{x}/{y}` 的地址 |
| `route.map.tile-directory`、`tile-format` | 可选本地 XYZ 目录，布局为 `z/x/y.ext`，格式 `png`、`jpg`、`webp`。本地目录可与指向同源瓦片接口的 URL 一起配置 |
| `route.map.overlay-path` | 可选 GeoJSON 底图文件，用于展示边界或参考图层 |
| `route.map.tile-attribution`、`center`、`zoom`、`max-zoom`、`tile-max-native-zoom` | 瓦片署名、地图中心、初始/最大显示缩放、瓦片原生最高层级 |
| `route.map.tile-parent-fallback` | 本地 PNG 缺失、损坏或带透明遮罩时，用父级瓦片的对应范围填补 |
| `route.search.*` | 各方式默认吸附半径、最大停靠点及规避区数量、顶点上限、搜索超时、访问状态数和并发搜索数 |

配置 OSM PBF 后，由 GraphHopper 规划公路。铁路、航空、水路及显式换乘边由 NDJSON 网络处理。公路联运可调用 GraphHopper 规划到附近候选站点或从站点离开的公路段，每一程尝试公路直达、非公路路网方案及前后公路接驳中段方案。混合结果受候选站数量和搜索限额约束。分片目录逐个读取直接子文件中的 `.ndjson`、`.ndjson.gz`，无需把全国数据合并成单个文件。修改数据后重启。解析错误会报告文件和行号。地图、规避区与路网使用 WGS84 经纬度；Leaflet 瓦片使用常见的 Web Mercator XYZ。其他坐标基准需要在导入数据前统一。

### OSM 公路规划能力

- GraphHopper 使用 OSM 有向道路与转向限制，坐标吸附到可通行的实际路段。可按坐标、地图选点或离线城市名称设置有序途经点。停靠点按 GraphHopper 的最近可通行边定位，API 的 snapCandidatesPerMode 可留空或填 1。
- 复用多边形硬规避及软惩罚。支持高速、轮渡、收费和非铺装排除，以及 OSM 有标注时的限高、限宽、限长、限重和轴重。货运使用 OSM 已标注的货车限制。运营方、排放等级、无障碍和危化品准入等完整属性需要单独数据来源。
- 支持最短、最快、费用、碳排、风险和自定义权重。公里数和几何来自 OSM。费用、碳排及风险来自 application.yml 的估算参数，路段耗时来自 OSM 派生车速与时间倍率。OSM 边 ID 形式为 osm-编号，在同一图缓存版本内有效。公路常用等级为 motorway、trunk、primary、secondary、residential，标签包括 TOLL、HIGHWAY、FERRY、UNPAVED、HAZMAT_RESTRICTED。
- 默认将时间下界预处理为 Landmarks，长途搜索可利用该索引，仍保留请求级的权重和规避区。遇到极长路径、大规避区或大量备选时，响应受配置中的时间和访问状态上限约束。
- 离线底图全国到 Z8。路径规划的自动定位、手动缩放和瓦片接口最高为 Z12。跨界瓦片完整渲染，缺少高清瓦片的地区使用父级瓦片显示。 [瓦片来源和生成方式](offline-map/README.md)

下面是一个真实公路请求。

```bash
curl -X POST http://localhost:18080/api/routes -H "Content-Type: application/json" --data-binary "@examples/osm-route-request.json"
```

### 高程与多方式原始数据

三维公路图由 PBF 和高程瓦片共同生成，首次建图缺少瓦片时由 GraphHopper 下载。当前目录已提前准备 CGIAR 高程瓦片，二维和三维图使用不同缓存。更换高程来源、插值或采样配置会重建三维图。若以相同配置替换高程数据内容，可将旧三维缓存迁出后重建。全国首次建图耗时较长。

坡度和爬升基于地形高程估算，公路选路使用 GraphHopper 路段坡度与方向。约 90 米的名义网格和 GraphHopper 坡度编码会限制精度，陡坡值可能达到编码上限。桥面和隧道高程由导入器插值。限高、限重、轴重、净空和吃水使用明示标签或后续提供的专项数据。启用 `requireKnownLimits` 时，对已输入的尺寸或载荷约束，跳过对应限值未知的桥隧或水路段。默认条件允许途经缺少相应限值的路段，页面将缺失限高、限重显示为「未知」。

```powershell
python -m pip install osmium shapely
python scripts/osm_to_multimodal.py staticFile/osm/china-261111.osm.pbf staticFile/network --waterways marked
python scripts/osm_water_areas.py staticFile/osm/china-261111.osm.pbf staticFile/network/water-areas-full.ndjson.gz
```

- 铁路和水路沿 OSM 已建线路及共享节点构建有向图，保留方向、桥隧和已标注的限制。标记的堰、坝和瀑布会断开水路，已标注的船闸可保留拓扑。没有共享拓扑节点的交叉线不会自动连通。
- 水路同时支持已有航道图和水面搜索。站点 ID 和距已建航道节点 200 米以内的坐标优先尝试已有航道图，实际半径也受请求吸附半径限制。图中无法连通时可沿水面推算，避开陆地、岛屿和硬规避区域。启用「仅走标注通航河段」可将请求限制到已有航道图。
- `route.search.require-marked-waterways` 控制已有水路图中允许的边。水面搜索由 `route.open-water.ocean-areas-path` 启用，配置为空时回到已有航道图。
- 水面搜索优先尝试粗网格；遇到无法连通的窄水道，再在岸线、岛屿和规避区附近局部细化至 25 米，开阔水面保持粗网格。每条候选连接和简化后的线段都检查完整水面覆盖。跨分块时先检查各分块能完整覆盖的线段区间，必要时使用几何叠加校验。所有行程均找到后再简化，简化达到时间上限时返回已校验的原始路径。
- 机场目录来自具有 IATA 编码的 OSM 机场。两机场之间使用直线几何，规避区和途经点依然生效。铁路、水路及航空的时间、价格、碳排和风险为配置估算，可为导入器提供 `--rates` JSON，各模式对应 `[速度公里/小时, 元/公里, 千克/公里, 风险/公里]`。
- 水路码头的名称挂在现有航道节点上。坐标点位于水面时直接接入，邻近岸边的陆地点默认在 5 公里内寻找水面，并保留原始选点供用户核对。结果单独显示选点到水面的距离，航段从实际水面开始。公路联运的水路中段也可使用水面搜索。
- 水路模式在 Z9 及以上叠加同一 PBF 提取的本地水面边界，补充低层级瓦片中泛化的河岸线。海上航段沿已有 OSM 航线几何。水面图层路径可通过 `route.map.water-areas-path` 配置。
- 铁路站点按照附近的铁路网络节点连接。生成的地点目录追加到原有示例城市目录，供选点反查和搜索。名称缺失或地点偏离时保留用户原始经纬度。

内陆水面现使用 `water-areas-full.ndjson.gz`，保留相邻河段共享顶点，避免逐面简化造成河段接缝断开。岸边选点会联合选择可连通的水面候选，原始选点、吸附点和距离仍保留；点接触不作为可通行连接。短途从较小范围开始搜索，再按需扩大。

### NDJSON 路网文件格式

每行是一个节点或一条有向边。节点、边各自使用全局唯一 ID。节点必须明确所属方式，公路路口、铁路车站、机场、水运码头可以处在相同坐标，方式切换由显式 `TRANSFER` 边连接。全国接入时应保留真实连通关系、单行方向、接驳设施和可通行的线路几何。

```ndjson
{"type":"node","id":"rd-sh","name":"上海","mode":"ROAD","lon":121.4737,"lat":31.2304}
{"type":"node","id":"rd-nj","name":"南京","mode":"ROAD","lon":118.7969,"lat":32.0603}
{"type":"edge","id":"rd-sh-nj","from":"rd-sh","to":"rd-nj","mode":"ROAD","bidirectional":true,"edgeClass":"expressway","tags":["TOLL","HIGHWAY"],"km":301,"minutes":201,"price":141.47,"carbonKg":48.76,"risk":4.82}
```

- 节点需提供 `id`、`mode`、`lon`、`lat`，`name` 用于名称检索。边需提供 `id`、`mode`、`from`、`to`、`km`、`minutes`。普通边的时间和距离须为正。换乘边距离可为零。`WATER_DOCK` 边用于名称别名，端点与航道节点重合且各项代价为零。
- `bidirectional: true` 生成一条反向边，ID 为原 ID 加 `~reverse`。若两个方向的指标或限制不同，分别提供两条有向边。 `closed: true` 在加载时跳过该边及其反向。
- `geometry` 使用 `[[经度,纬度],...]`，顺序从 `from` 到 `to`。首尾须与端点吻合，容差 5 米。省略几何时使用端点连线，规避判定也基于此连线。国内外有跨 180° 经线的线路时，需要在数据准备阶段处理。
- 可选 `price` 为人民币元，`carbonKg` 为千克，`risk` 为可累加的风险分值，缺省为 0。风险、碳排和费用目标依赖这些属性的覆盖率和计算口径。
- 可选 `edgeClass`、`operator`、`tags` 用于筛选和偏好。预设避让项识别 `TOLL`、`HIGHWAY`、`FERRY`、`UNPAVED`，其余标签可通过请求自定义。
- `limits` 支持 `heightM`、`widthM`、`lengthM`、`weightT`、`axleT`、`draftM`、`minEmissionClass`、`accessible`、`hazardousAllowed`、`travelers`。客货类型为 `PASSENGER` 或 `FREIGHT`。未填尺寸、载重、排放、客货属性时，按该边未声明对应限制处理。开启无障碍或危化通行要求时，对应属性须显式为 `true`。
- 仅有节点或两条几何线相交时，拓扑仍以有向边的端点 ID 为准。数据制作阶段可用拆节点、拆边表达禁转、掉头或连接规则。

### 从已拓扑化的 GIS 数据转换

可使用 Python 3.8+ 的标准库转换器。Point 提供节点，LineString 提供边；边的属性需要包含 `from`、`to`、`km`、`minutes`。输入可用 FeatureCollection，也可以使用 `--geojsonl` 逐行处理 GeoJSON Feature。输出文件名以 `.gz` 结尾时自动压缩。

```bash
python scripts/geojson_to_network.py examples/road.geojson examples/road-converted.ndjson.gz --mode ROAD
```

把输出路径填到 `route.network.road` 后重启，可用节点 `rd-sh` 到 `rd-nj` 验证配置数据。大数据宜按方式及区域导出 Feature 行和 NDJSON 分片。需要导入自定义 NDJSON 引擎的原始地理图层和时刻表等上游格式需先经 GIS 或 ETL 处理，把真实连接、方向、限制和分时成本归一到节点及边字段。

### 构建海面连通数据

运行配置已切换到 `staticFile/network/ocean-areas-osm.ndjson.gz`，覆盖东经 100–140 度、北纬 0–55 度，并与 PBF 提取的内陆水面共同使用。新海面来自完整分辨率 OSM water polygons，以同分辨率 land polygons 排除陆地和岛屿，保留原始岸线顶点，按 0.25 度分块。当前生成 19,975 个海面多边形，约 704 万个坐标点，压缩文件约 50 MB。原有 Natural Earth 海面文件保留备用，运行时不再使用它。

将两个原始 ZIP 放到 `staticFile/network/coastline/` 后，无需手动解压，执行：

```powershell
python -m pip install "shapely>=2" "pyshp>=2.3"
python scripts/import_osm_ocean.py staticFile/network/coastline/water-polygons-split-4326.zip staticFile/network/coastline/land-polygons-split-4326.zip staticFile/network/ocean-areas-osm.ndjson.gz
python -m unittest discover -s scripts -p test_import_osm_ocean.py -v
```

转换器检查 WGS84 投影、先按范围筛选、修复无效几何，并对每个分块扣除完整分辨率陆地。输出不简化岸线，以保留小岛和窄水道。成功后原子替换数据文件，并生成同名 `.metadata.json` 记录源文件、范围、分块和坐标数量。可用 `--bounds 西 南 东 北` 调整范围，或用 `--tile-degrees` 调整分块大小。ZIP 保持原样，临时解压文件会自动清理。

旧版海面构建方式仍可单独使用：

```powershell
python -m pip install osmium shapely pyshp
curl.exe -L --fail --output staticFile/network/coastline/ne_10m_land.zip https://naciscdn.org/naturalearth/10m/physical/ne_10m_land.zip
python scripts/build_open_water.py staticFile/osm/china-261111.osm.pbf staticFile/network/coastline/ne_10m_land.zip staticFile/network/ocean-areas.ndjson.gz --cache staticFile/network/coastline
```

`route.open-water` 可配置海面文件、最小和最大网格、搜索边界外扩距离，以及速度、费用、碳排和风险估算系数。当前最小网格为 25 米，最大为 2 公里；局部细化减少长距离搜索在开阔水面的访问量。水面路径按途经点顺序逐程搜索，每条连续线段都限制在已加载水面内，当前返回一条路径。搜索精度还受网格采样和源数据覆盖限制。水深、船舶吃水和实时禁航需要额外资料；启用「排除限值未知路段」并输入相应尺寸时，水面推算会被排除。纯铁路及航空规划沿用各自路网。

打包后可通过脚本启动或重启，并等待健康接口就绪。脚本仅会停止占用指定端口且使用本项目绝对 JAR 路径的 Java 进程；若端口被其他进程占用会报错。日志写入 `dist/logs/`，进程号写入 `dist/route-planner.pid`。当前机器默认 Java 为 8，须显式指定 JDK 25：

```powershell
.\scripts\restart.ps1 -JavaExecutable 'D:\develop\environment\jdk\jdk-25\bin\java.exe'
python scripts/check_service.py --verify-geometry
```

在线检查涵盖六个沿海及湖泊案例、规避区、途经点、四种方式示例、未知吃水限制和陆地点拒绝，以及地图静态资源。`--verify-geometry` 额外使用 Shapely 和本地水面数据独立检查水面路径的连续覆盖，结果保存到 `dist/service-validation.json`。

海岸数据依据 [OSM 海岸线方向约定](https://wiki.openstreetmap.org/wiki/Tag:natural%3Dcoastline)，离线底图仍使用 [Natural Earth 数据](https://www.naturalearthdata.com/downloads/10m-physical-vectors/10m-land/)，保留项目现有的 OSM 和 Natural Earth 署名。

## 规划 API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/health` | 数据集状态、节点数、边数及可用方式。无可用边时返回 503 |
| GET | `/api/config` | 前端所需的路网信息、地图地址与搜索限额 |
| GET | `/api/nodes?q=南京&mode=ROAD&limit=15` | 查找节点。可按精确 ID 查询，名称和 ID 也可模糊检索已命名节点 |
| GET | `/api/map/reverse?lon=112.543112&lat=37.876958&modes=ROAD` | 离线查询附近的道路与参考地名，距离单位为公里。缺少匹配时，相应字段返回 null。modes 可用逗号分隔 |
| GET | `/api/map/demo` | 演示路网概览 |
| GET | `/api/map/overlay` | 配置的 GeoJSON 底图 |
| GET | `/api/map/water-areas` | 按 west、south、east、north 返回视野内的 OSM 水面 GeoJSON |
| GET | `/api/map/tiles/{z}/{x}/{y}.{extension}` | 配置的本地瓦片 |
| POST | `/api/routes` | 提交规划请求 |

```bash
curl -X POST http://localhost:18080/api/routes -H "Content-Type: application/json" --data-binary "@examples/osm-route-request.json"
```

PowerShell 下可使用 `curl.exe`。响应包含 `dataset`、`routes`、`visitedStates`、`warnings`，路线提供总指标、优化得分、实际换乘次数、原始和吸附停靠点、分程模式、路径边 ID 与几何。

| 请求字段 | 含义 |
| --- | --- |
| `stops` | 顺序为起点、途经点、终点。每点填 `nodeId` 或 `lon` 和 `lat`，可附 `modes` 限定方式 |
| `modes` | `ROAD`、`RAIL`、`AIR`、`WATER` 的非空数组，默认公路。多选时可搜索显式换乘 |
| `legModes` | 可选，每程一个方式，数量为停靠点数减一，null 表示自动。ROAD 限定该程公路；其他方式可带公路接驳。例：AIR, ROAD 表示首程航空、末程公路。`stops[].modes` 仍约束停靠点的接入方式 |
| `objective` | `FASTEST`、`SHORTEST`、`CHEAPEST`、`LOW_CARBON`、`LOW_RISK`、`BALANCED`、`CUSTOM` |
| `weights` | 自定义模式下的 `km`、`minutes`、`price`、`carbonKg`、`risk` 非负权重，缺省项为 0，至少一项为正 |
| `constraints` | `avoidTolls`、`avoidHighways`、`avoidFerries`、`avoidUnpaved`、`requireAccessible`、`hazardousCargo`、`traveler`、各载具尺寸和载重限制、`emissionClass`、`maxEdgeRisk`、`maxTransfers`、`excludedEdgeIds`、`excludedClasses`、`excludedOperators`、`excludedTags`、`requiredTags` |
| `preferences` | `modeMultipliers`、`classMultipliers`、`timeMultipliers`，默认 1。 `transferPenalty` 默认为 15，`snapPenaltyPerKm` 默认为 10 |
| `avoidAreas` | 每区可传 `name`、`policy`、`modes`、`penalty` 和 `rings`。首环为外环，其余为孔洞，支持自动闭合。默认硬规避 |
| `snapRadiusKm`、`snapCandidatesPerMode` | 覆盖各方式的搜索半径（0–300 km），指定每种方式每点保留 1–12 个近邻 |
| `alternatives`、`maxAlternativeOverlap` | 包含主路线的期望条数（1–4），以及备选与已接受路线的最大重合比例（0–1，默认 0.8） |

`BLOCK` 区域拦截与多边形相交的线路，包括边界接触和吸附连线。 `PENALIZE` 只影响得分，每经过一条相交边加一次惩罚，多个区域可叠加。区域方式留空则适用所有边；指定方式时，也适用于与其关联的换乘边。标签及运营方过滤按原值匹配，也应用于换乘边。按 ID 临时排除双向边时，可同时传入原 ID 和带 ~reverse 的 ID。

错误响应形如 `{"code":"NO_ROUTE","message":"…"}`。400 表示输入无效，422 表示方式不可用、吸附失败或约束下无解，503 表示数据为空、搜索并发已满或触达搜索限额。

## 求解方式与交付状态

- 使用有向图和 STRtree 查找停靠点附近节点。A* 状态包括当前节点、下一停靠点，以及设置上限时的累计换乘数。零启发值时按 Dijkstra 搜索。主路线在选定的候选节点、边限制与搜索限额内按总代价优化。
- 边代价由调整后的时间、距离、费用、碳排和风险加权，再乘方式及线路倍率，并加换乘和规避惩罚。经纬度停靠点另加吸附距离惩罚。可按需求将惩罚设为 0。展示的时长包含时间倍率及接驳边时间。吸附虚线是定位说明，距离和时间指标来自已建模的图边。
- 公路和独立图引擎通过重复搜索产生备选，并按共有线路长度过滤。公路参与联运时，从候选分程组合中选择备选，重合度按共有物理边数计算。换乘边不计入重合。返回数受连通性和搜索限额影响。
- 当前数据模型使用静态成本，目标为地理可达性。结果的用时、费用和碳排是估算。在地图路网存在数据缺口时，规划会反映当前导入拓扑。
- 自动化测试覆盖四种方式的有序途经、跨模式换乘与次数约束、规避区穿越和孔洞、无效多边形、超限和收费过滤、经纬度吸附、备选与自定义权重。测试命令为 `mvn -f backend/pom.xml test`。

全国三维公路图含 12,766,895 个 GraphHopper 节点和 16,743,449 条图边。PBF 提取结果包括 10,109 个铁路站点、1,034 个水运站点、311 个机场和 534,371 条有名称的地点记录。详见 `staticFile/network/import-summary.json`。后端测试覆盖多方式引擎、GraphHopper 公路行为、桥隧限值、水路跨岸接驳拦截、水面绕岛、途经点、规避区、岸边吸附、窄水道局部细化、微小岛屿、分块接缝和瓦片回退，以及避高速索引与精确搜索的一致性、缓存重载、配置绑定和搜索限额分类。另有 3 项 Python 转换测试。

技术文档可查阅 [Spring Boot 系统要求](https://docs.spring.io/spring-boot/4.0/system-requirements.html)、[Vue 快速开始](https://vuejs.org/guide/quick-start.html)、[Leaflet 1.9.4 API](https://leafletjs.com/reference-1.9.4.html) 和 [JTS 文档](https://locationtech.github.io/jts/)。


## 第七阶段：多式联运路线可视化

沿用 Leaflet 和现有底图，仅调整前端展示。交通方式统一定义于 `frontend/src/routeVisuals.js`，`domain.js` 复用其样式并关联现有图标，`ModeKey.vue` 供图例和结果详情共用。公路蓝色实线、铁路橙色虚线、航空紫色点划线、水路青色实线；接驳使用灰色短虚线。

`RouteMap.vue` 逐段读取原始 `segments[].geometry`，不补齐缺失坐标、不连接断点。各方案分开绘制，切换方案仅更新线宽、透明度和前后顺序，只有新结果到达时才重建线路。仅显示当前方案的一组停靠点；起点绿色、终点红色、途经点橙色。换乘标记使用实际 `TRANSFER` 端点，相同位置合并；未返回独立换乘段时，仅在相邻模式共享完全相同的实际坐标处标注衔接，并在弹窗中说明。

点击结果方案或地图上的备选线路可切换方案并定位完整路线。点击运输路段或当前方案线路可高亮、定位对应路段；“查看全程”恢复完整视野。点击换乘节点显示已有节点 ID、经纬度、两端交通方式和接驳段已返回的距离、用时。交互状态由 `App.vue` 统一管理，`RouteResult.vue` 与地图共用所选方案和路段索引。绘制规避区或选点时暂停线路点击层。

数据限制：模型没有完整的中间节点名称目录，也没有单独的换乘站详细资料。出发、到达地点仅在已有 `stops[].nodeId/name/snapped` 中按实际坐标匹配，无法匹配时保留后端 ID；不存在的字段不展示。缺少有效线路坐标的路段保留已有详情，但禁用地图定位。不额外生成线路或站点数据；GeoJSON 导出仍读取原始响应。

验证命令：`node --test frontend/tests/route-visuals.test.mjs`、`npm --prefix frontend run build`。测试夹具为两组原始 API 响应的 gzip 副本，未接入生产界面。后端和配置在 `dist/stage7-baseline.json` 中保存了修改前校验值，用于确认本阶段未修改规划能力。

## 长途公路搜索优化

全国路网的普通时间地标索引允许高速通行。查询要求避高速时，这些下界过于宽松，可能在有路可走的情况下用完访问状态预算。外部配置 `route.graphhopper.avoid-highways-landmarks-enabled: true` 会为同一张公路图生成独立的非高速时间地标索引，只有明确排除 HIGHWAY 的公路查询使用它；其他查询继续使用原索引。真实道路、转向限制、途经顺序、评分和接口结构均沿用原实现。索引只提供不超过实际剩余代价的搜索下界，未提高 A* 的 epsilon，也不裁剪绕行走廊。

索引保存在当前公路缓存内的 `avoid-highways-lm-v1` 子目录。首次生成需要数分钟，完成后写入标识文件并原子切换目录；以后启动直接读取。不同进程通过文件锁防止同时生成，未完成的临时目录不会被当作有效索引。更换 PBF 后会在对应的新公路缓存内重新生成。该配置可关闭以使用原有普通地标索引，不要求重新导入道路数据。

默认仍使用每次 400 万个访问状态、20 秒、最多 2 个并发搜索。公路错误保留 `SEARCH_LIMIT` 错误码，提示区分时间耗尽与状态耗尽。服务日志记录方式、目标、停靠点数量、避高速条件、耗时、成功结果的访问状态数及失败原因，便于复现。`scripts/benchmark_search.py --report dist/search-after.json` 可重测用户三点避高速请求及长途、多途经点、联运和水路用例；测量包含机器负载与缓存影响，不是固定性能承诺。复杂水域绕行和其他未覆盖条件仍可能触及搜索预算。

外部配置 `route.graphhopper.distance-landmarks-enabled: true` 启用公路距离地标索引。最短、最省等时间权重为零并有正距离代价下界的查询使用距离索引中的全部地标，明确避高速的查询优先沿用非高速索引。索引首次在同一公路缓存内生成 `distance-lm-v1`，后续直接加载，无需重新导入 PBF。

两点自动联运先计算公路主方案，再比较候选航班、铁路或水路。已有足够相互独立且得分更优的候选时，省略公路备选搜索。需要公路备选时复用已找到的公路主方案。
