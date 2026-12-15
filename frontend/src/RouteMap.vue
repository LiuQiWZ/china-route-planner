<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import L from 'leaflet'
import { Check, Focus, Layers3, Minus, Plus, Undo2, X } from '@lucide/vue'
import { count, duration, TRANSPORT } from './domain'
import ModeKey from './ModeKey.vue'
import { hasNumber, modeStyle, nodeTitle, positionKey, routePoints, segmentPaths, transferNodes, validPosition } from './routeVisuals'

const props = defineProps({
  config: Object, overview: Object, osmRoad: Boolean, modes: Array, stops: Array, areas: Array, sketch: Array,
  interaction: String, routes: Array, active: Number, fitVersion: Number,
  selectedSegment: Number, segmentFocusVersion: Number,
  panelOpen: Boolean, demoMode: Boolean,
})
const emit = defineEmits(['map-click', 'finish', 'undo', 'cancel', 'select', 'select-segment'])
const container = ref()
const cursor = ref('')
const zoomLevel = ref(0)
const zoomLabel = computed(() => 'Z' + zoomLevel.value)
const tileLabel = computed(() => {
  const config = props.config
  if (!config?.tileUrl) return config?.overlayUrl ? '矢量底图' : '经纬度网格'
  if (config.tileUrl.startsWith('/api/map/tiles/')) return '离线底图'
  return '瓦片底图'
})
const overlayWarning = ref('')
const tileWarning = ref('')
const waterVisible = ref(false)
const legendOpen = ref(typeof window !== 'undefined' ? window.innerWidth > 600 : true)
const failedTiles = new Map()
let map, base, overlay, grid, demo, route, hits, markers, polygons, resize, overlayRequest
let waterLayer, waterRequest, waterQuery = ''
let flowLayer, flowRenderer, arrowsLayer
let routeEntries = []
const showTransferKey = computed(() => transferNodes(props.routes[props.active]).length > 0)
const toLatLng = p => [p.lat, p.lon]
const ringLatLng = ring => ring.map(([lon, lat]) => [lat, lon])
const osmAttribution = '&copy; <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener noreferrer">OpenStreetMap contributors</a>'
const fallback = { center: [35, 105], zoom: 5, maxZoom: 19 }

onMounted(() => {
  const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  map = L.map(container.value, { zoomControl: false, preferCanvas: true, zoomSnap: 0.25, zoomDelta: 1,
    worldCopyJump: false, doubleClickZoom: true, zoomAnimation: !reducedMotion, fadeAnimation: !reducedMotion }).setView(fallback.center, fallback.zoom)
  map.attributionControl.setPrefix(false)
  map.createPane('grid').style.zIndex = 250
  map.createPane('overview').style.zIndex = 320
  map.createPane('water').style.zIndex = 345
  map.createPane('regions').style.zIndex = 370
  map.createPane('routes').style.zIndex = 430
  map.createPane('routeFlow').style.zIndex = 435
  map.createPane('routeFlow').style.pointerEvents = 'none'
  map.createPane('routeHits').style.zIndex = 440
  map.createPane('routeArrows').style.zIndex = 445
  map.createPane('routeArrows').style.pointerEvents = 'none'

  flowRenderer = L.svg({ pane: 'routeFlow', padding: 0.5 })
  grid = L.layerGroup().addTo(map)
  demo = L.layerGroup().addTo(map)
  waterLayer = L.geoJSON(null, { pane: 'water', interactive: false,
    style: { fillColor: '#9fcde9', color: '#6198bd', weight: 0.9, fillOpacity: 0.79 } }).addTo(map)
  polygons = L.layerGroup().addTo(map)
  route = L.layerGroup().addTo(map)
  flowLayer = L.layerGroup().addTo(map)
  hits = L.layerGroup().addTo(map)
  arrowsLayer = L.layerGroup().addTo(map)
  markers = L.layerGroup().addTo(map)

  L.control.scale({ position: 'bottomleft', imperial: false, maxWidth: 110 }).addTo(map)
  map.on('moveend', () => {
    drawGrid()
    updateTileWarning()
    updateWaterLayer()
    updateRouteArrows()
  })
  map.on('zoomend', () => {
    zoomLevel.value = map.getZoom()
    updateRouteArrows()
  })
  map.on('mousemove', ({ latlng }) => {
    const point = latlng.wrap()
    const lon = Math.abs(point.lng).toFixed(4) + '° ' + (point.lng < 0 ? 'W' : 'E')
    const lat = Math.abs(point.lat).toFixed(4) + '° ' + (point.lat < 0 ? 'S' : 'N')
    cursor.value = lon + ' · ' + lat
  })
  map.on('mouseout', () => { cursor.value = '' })
  map.on('click', ({ latlng }) => {
    if (!props.interaction) return
    const p = latlng.wrap()
    emit('map-click', { lon: +p.lng.toFixed(6), lat: +p.lat.toFixed(6) })
  })
  resize = new ResizeObserver(() => map?.invalidateSize({ pan: false }))
  resize.observe(container.value)
  changeBase()
  updateOsmAttribution()
  drawReferenceLayers()
  drawRoutes()
  if (props.routes.length) fit()
})

onBeforeUnmount(() => {
  overlayRequest?.abort()
  waterRequest?.abort()
  resize?.disconnect()
  map?.remove()
  map = null
})

watch(() => props.config, changeBase)
watch(() => [props.osmRoad, props.config?.waterAreasUrl], updateOsmAttribution)
watch(() => [props.modes.includes('WATER'), props.config?.waterAreasUrl], updateWaterLayer)
watch(() => [props.areas, props.sketch, props.overview, props.modes], drawReferenceLayers, { deep: true })
watch(() => props.routes, drawRoutes)
watch(() => props.stops.map(stop => validPosition(stop.position) ? positionKey(stop.position) : '').join('|'), drawMarkers)
watch(() => props.active, () => { updateRouteStyles(); drawMarkers() })
watch(() => props.selectedSegment, updateRouteStyles)
watch(() => props.segmentFocusVersion, () => nextTick(fitSegment))
watch(() => props.fitVersion, () => nextTick(fit))
watch(() => props.interaction, value => {
  if (!map) return
  if (value) map.doubleClickZoom.disable()
  else map.doubleClickZoom.enable()
  if (value) hits.removeFrom(map)
  else hits.addTo(map)
  drawMarkers()
})

function updateOsmAttribution() {
  if (!map) return
  if (props.osmRoad || props.config?.waterAreasUrl) map.attributionControl.addAttribution(osmAttribution)
  else map.attributionControl.removeAttribution(osmAttribution)
}

function changeBase() {
  if (!map) return
  if (base) map.removeLayer(base)
  if (overlay) map.removeLayer(overlay)
  overlayRequest?.abort()
  overlayWarning.value = ''
  failedTiles.clear()
  tileWarning.value = ''
  const config = props.config || fallback
  map.setMaxZoom(config.maxZoom)
  map.setView(config.center, config.zoom)
  zoomLevel.value = map.getZoom()
  if (config.tileUrl) {
    const safeAttribution = document.createElement('span')
    safeAttribution.textContent = config.tileAttribution || ''
    base = L.tileLayer(config.tileUrl, { attribution: safeAttribution.innerHTML, maxZoom: config.maxZoom, maxNativeZoom: config.tileMaxNativeZoom ?? undefined, noWrap: true })
    base.on('tileerror', event => {
      failedTiles.set(tileKey(event.coords), event.coords)
      updateTileWarning()
    })
    base.on('tileload tileunload tileabort', event => {
      failedTiles.delete(tileKey(event.coords))
      updateTileWarning()
    })
    base.addTo(map)
  }
  if (config.overlayUrl) {
    overlayRequest = new AbortController()
    const task = overlayRequest
    fetch(config.overlayUrl, { signal: task.signal }).then(response => {
      if (!response.ok) throw new Error('底图图层无法加载')
      return response.json()
    }).then(data => {
      if (!map || task.signal.aborted) return
      overlay = L.geoJSON(data, { pane: 'overview', interactive: false,
        style: { color: '#8197b8', fillColor: '#a9bfdd', weight: 1, fillOpacity: 0.13 } }).addTo(map)
    }).catch(() => { if (!task.signal.aborted) overlayWarning.value = '底图图层无法加载' })
  }
  drawGrid()
  updateWaterLayer()
}

async function updateWaterLayer() {
  if (!map || !waterLayer) return
  const url = props.config?.waterAreasUrl
  if (!url || !props.modes.includes('WATER') || map.getZoom() < 9) {
    waterRequest?.abort()
    waterQuery = ''
    waterLayer.clearLayers()
    waterVisible.value = false
    return
  }
  const bounds = map.getBounds().pad(0.12)
  const west = Math.max(-180, Math.floor(bounds.getWest() * 50) / 50)
  const south = Math.max(-90, Math.floor(bounds.getSouth() * 50) / 50)
  const east = Math.min(180, Math.ceil(bounds.getEast() * 50) / 50)
  const north = Math.min(90, Math.ceil(bounds.getNorth() * 50) / 50)
  if (west >= east || south >= north || east - west > 16 || north - south > 12) return
  const query = url + (url.includes('?') ? '&' : '?') + new URLSearchParams({ west, south, east, north })
  if (query === waterQuery) return
  waterQuery = query
  waterRequest?.abort()
  const task = waterRequest = new AbortController()
  try {
    const response = await fetch(query, { signal: task.signal })
    if (!response.ok) throw new Error('水面图层无法加载')
    const collection = await response.json()
    if (!task.signal.aborted) {
      waterLayer.clearLayers().addData(collection)
      waterVisible.value = collection.features.length > 0
    }
  } catch {
    if (!task.signal.aborted) waterQuery = ''
  }
}

function tileKey({ x, y, z }) {
  return [z, x, y].join('/')
}

function updateTileWarning() {
  if (!map || !base || !failedTiles.size) {
    tileWarning.value = ''
    return
  }
  const zoom = Math.min(Math.round(map.getZoom()), base.options.maxNativeZoom ?? Infinity)
  const scale = map.getZoomScale(map.getZoom(), zoom)
  const halfSize = map.getSize().divideBy(scale * 2)
  const center = map.project(map.getCenter(), zoom)
  const min = center.subtract(halfSize)
  const max = center.add(halfSize)
  const size = base.getTileSize()
  const visibleFailure = Array.from(failedTiles.values()).some(({ x, y, z }) => z === zoom &&
    x * size.x < max.x && (x + 1) * size.x > min.x &&
    y * size.y < max.y && (y + 1) * size.y > min.y)
  tileWarning.value = visibleFailure ? '部分瓦片无法加载' : ''
}

function drawGrid() {
  if (!map) return
  grid.clearLayers()
  if (props.config?.tileUrl) return
  const bounds = map.getBounds()
  const zoom = map.getZoom()
  const step = zoom < 5 ? 10 : zoom < 7 ? 2 : zoom < 9 ? 0.5 : zoom < 11 ? 0.1
    : zoom < 13 ? 0.025 : zoom < 15 ? 0.005 : zoom < 17 ? 0.001 : zoom < 19 ? 0.00025 : 0.00005
  const south = Math.max(-85, bounds.getSouth()), north = Math.min(85, bounds.getNorth())
  const west = Math.max(-180, bounds.getWest()), east = Math.min(180, bounds.getEast())
  const style = { pane: 'grid', color: '#cbd5e1', opacity: 0.45, weight: 1, interactive: false }
  for (let lon = Math.ceil(west / step) * step; lon < east; lon += step) {
    L.polyline([[south, lon], [north, lon]], style).addTo(grid)
  }
  for (let lat = Math.ceil(south / step) * step; lat < north; lat += step) {
    L.polyline([[lat, west], [lat, east]], style).addTo(grid)
  }
}

function drawReferenceLayers() {
  if (!map) return
  for (const layer of [demo, polygons]) layer.clearLayers()

  for (const link of props.overview?.links || []) {
    if (!props.modes.includes(link.mode)) continue
    const style = modeStyle(link.mode)
    for (const path of segmentPaths(link)) L.polyline(path.map(toLatLng), { pane: 'overview', color: style.color, weight: 1.6,
      dashArray: style.dashArray, opacity: 0.35, interactive: false }).addTo(demo)
  }
  if (!props.config?.tileUrl) {
    for (const place of props.overview?.places || []) {
      const label = document.createElement('span')
      label.textContent = place.name
      L.circleMarker(toLatLng(place.position), { pane: 'overview', radius: 2.5, color: '#8294ae',
        fillOpacity: 1, weight: 1, interactive: false })
        .bindTooltip(label, { permanent: true, direction: 'top', className: 'city-label', offset: [0, -2] })
        .addTo(demo)
    }
  }

  for (const area of props.areas) {
    const soft = area.policy === 'PENALIZE'
    L.polygon(area.rings.map(ringLatLng), { pane: 'regions', color: soft ? '#be7c18' : '#dc4f58',
      fillOpacity: 0.18, weight: 2, dashArray: soft ? '5 5' : undefined, interactive: false }).addTo(polygons)
  }
  if (props.sketch.length) {
    const points = ringLatLng(props.sketch)
    const color = '#d54c59'
    const style = { pane: 'regions', color, weight: 2, fillOpacity: 0.13, dashArray: '5 5', interactive: false }
    if (points.length >= 3) L.polygon(points, style).addTo(polygons)
    else L.polyline(points, style).addTo(polygons)
    for (const point of points) L.circleMarker(point, { ...style, dashArray: null, fillOpacity: 1, radius: 4 }).addTo(polygons)
  }
}

function drawRoutes() {
  if (!map) return
  route.clearLayers()
  hits.clearLayers()
  routeEntries = []
  props.routes.forEach((candidate, routeIndex) => {
    ;(candidate.segments || []).forEach((segment, segmentIndex) => {
      const style = modeStyle(segment.mode)
      for (const path of segmentPaths(segment)) {
        const points = path.map(toLatLng)
        const halo = L.polyline(points, { pane: 'routes', color: '#fff', weight: 6, interactive: false }).addTo(route)
        const line = L.polyline(points, { pane: 'routes', color: style.color, dashArray: style.dashArray,
          weight: 4, lineCap: 'round', lineJoin: 'round', interactive: false }).addTo(route)
        const hit = L.polyline(points, { pane: 'routeHits', weight: 14, opacity: 0,
          bubblingMouseEvents: false }).addTo(hits)
        const tooltip = document.createElement('span')
        tooltip.textContent = `方案 ${routeIndex + 1} · 第 ${segmentIndex + 1} 段 · ${style.name}`
        hit.bindTooltip(tooltip, { sticky: true })
        hit.on('click', () => {
          if (props.interaction) return
          if (routeIndex !== props.active) emit('select', routeIndex)
          else emit('select-segment', segmentIndex)
        })
        routeEntries.push({ routeIndex, segmentIndex, halo, line, hit })
      }
    })
  })
  updateRouteStyles()
  drawMarkers()
}

function updateRouteStyles() {
  if (!map) return
  const entries = [...routeEntries].sort((a, b) => Number(a.routeIndex === props.active) - Number(b.routeIndex === props.active)
    || Number(a.segmentIndex === props.selectedSegment) - Number(b.segmentIndex === props.selectedSegment))
  for (const entry of entries) {
    const active = entry.routeIndex === props.active
    const focused = active && entry.segmentIndex === props.selectedSegment
    const inspecting = active && props.selectedSegment != null && !focused
    entry.halo.setStyle({ weight: focused ? 8 : active ? 6 : 4, opacity: active ? .92 : .3 }).bringToFront()
    entry.line.setStyle({ weight: focused ? 6 : active ? 4 : 2.5, opacity: focused ? 1 : inspecting ? .45 : active ? .95 : .25 }).bringToFront()
    entry.hit.bringToFront()
  }
  updateRouteFlow()
  updateRouteArrows()
}

function updateRouteFlow() {
  if (!map || !flowLayer) return
  flowLayer.clearLayers()
  const selected = props.routes[props.active]
  if (!selected) return
  const inspecting = props.selectedSegment != null
  ;(selected.segments || []).forEach((segment, segmentIndex) => {
    if (segment.mode === 'TRANSFER') return
    const focused = segmentIndex === props.selectedSegment
    if (inspecting && !focused) return
    for (const path of segmentPaths(segment)) {
      const points = path.map(toLatLng)
      L.polyline(points, {
        pane: 'routeFlow',
        renderer: flowRenderer,
        color: '#ffffff',
        weight: focused ? 2.8 : 2.1,
        opacity: focused ? 0.72 : 0.56,
        dashArray: '8 24',
        lineCap: 'round',
        interactive: false,
        className: 'route-flow-pulse',
      }).addTo(flowLayer)
    }
  })
}

function updateRouteArrows() {
  if (!map || !arrowsLayer) return
  arrowsLayer.clearLayers()
  const selected = props.routes[props.active]
  if (!selected) return
  const size = map.getSize()
  if (size.x <= 0 || size.y <= 0) return

  const inspecting = props.selectedSegment != null
  let totalArrows = 0
  const maxArrows = 28

  for (let segmentIndex = 0; segmentIndex < (selected.segments || []).length; segmentIndex++) {
    if (totalArrows >= maxArrows) break
    const segment = selected.segments[segmentIndex]
    if (segment.mode === 'TRANSFER') continue
    if (inspecting && segmentIndex !== props.selectedSegment) continue

    const style = modeStyle(segment.mode)
    for (const path of segmentPaths(segment)) {
      if (totalArrows >= maxArrows) break
      const screenPts = path.map(p => map.latLngToContainerPoint(toLatLng(p)))
      let totalPx = 0
      const segLengths = []
      for (let i = 1; i < screenPts.length; i++) {
        const len = screenPts[i - 1].distanceTo(screenPts[i])
        segLengths.push(len)
        totalPx += len
      }
      if (totalPx < 44) continue

      const targets = []
      if (totalPx < 145) {
        targets.push(totalPx / 2)
      } else {
        const spacing = 148
        for (let d = 74; d <= totalPx - 42; d += spacing) targets.push(d)
      }

      let targetIdx = 0
      let accum = 0
      for (let i = 0; i < segLengths.length && targetIdx < targets.length; i++) {
        const segLen = segLengths[i]
        const startAccum = accum
        accum += segLen
        if (segLen < 1) continue
        const p0 = screenPts[i], p1 = screenPts[i + 1]
        const deg = Math.atan2(p1.y - p0.y, p1.x - p0.x) * (180 / Math.PI)

        while (targetIdx < targets.length && targets[targetIdx] <= accum) {
          const t = (targets[targetIdx] - startAccum) / segLen
          const cx = p0.x + (p1.x - p0.x) * t
          const cy = p0.y + (p1.y - p0.y) * t
          targetIdx++
          if (cx < -10 || cx > size.x + 10 || cy < -10 || cy > size.y + 10) continue
          if (totalArrows >= maxArrows) break
          const latlng = map.containerPointToLatLng([cx, cy])
          L.marker(latlng, {
            pane: 'routeArrows',
            interactive: false,
            keyboard: false,
            icon: L.divIcon({
              className: 'route-arrow-marker',
              html: `<svg viewBox="0 0 18 18" width="16" height="16" style="transform: rotate(${deg.toFixed(1)}deg)" aria-hidden="true"><path d="M6 4l6 5-6 5" fill="none" stroke="#ffffff" stroke-width="4.4" stroke-linecap="round" stroke-linejoin="round" stroke-opacity="0.96"/><path d="M6 4l6 5-6 5" fill="none" stroke="${style.color}" stroke-width="2.3" stroke-linecap="round" stroke-linejoin="round"/></svg>`,
              iconSize: [16, 16],
              iconAnchor: [8, 8],
            }),
          }).addTo(arrowsLayer)
          totalArrows++
        }
      }
    }
  }
}

function popupRow(root, label, value) {
  if (value == null || value === '') return
  const row = document.createElement('p')
  const name = document.createElement('strong')
  name.textContent = label + '：'
  row.append(name, document.createTextNode(String(value)))
  root.append(row)
}

function transferPopup(node, selected) {
  const root = document.createElement('div')
  root.className = 'transfer-info'
  const heading = document.createElement('strong')
  heading.textContent = '换乘节点'
  root.append(heading)
  popupRow(root, '经纬度', `${node.position.lon.toFixed(6)}, ${node.position.lat.toFixed(6)}`)
  const links = [...new Map(node.links.map(link => [link.segmentIndex, link])).values()]
  for (const link of links) {
    popupRow(root, '交通方式', [link.fromMode, link.toMode].filter(Boolean).map(mode => modeStyle(mode).name).join(' → '))
    popupRow(root, '节点', [...new Set(node.links.filter(item => item.segmentIndex === link.segmentIndex)
      .map(item => nodeTitle(selected, item.nodeId, node.position)).filter(Boolean))].join(' / '))
    if (link.explicit) {
      popupRow(root, '接驳出发', nodeTitle(selected, link.segment.from, link.segment.geometry?.[0]))
      popupRow(root, '接驳到达', nodeTitle(selected, link.segment.to, link.segment.geometry?.at(-1)))
      if (hasNumber(link.segment.metrics?.km)) popupRow(root, '接驳距离', count(link.segment.metrics.km, 2) + ' km')
      if (hasNumber(link.segment.metrics?.minutes)) popupRow(root, '预计用时', duration(link.segment.metrics.minutes))
    } else {
      popupRow(root, '前段节点', link.fromId)
      popupRow(root, '后段节点', link.toId)
      popupRow(root, '数据说明', '运输方式在此衔接，未返回独立换乘段。')
    }
  }
  return root
}

function drawMarkers() {
  if (!map) return
  markers.clearLayers()
  const selected = props.routes[props.active]
  const nodes = transferNodes(selected)
  const transfers = new Map(nodes.map(node => [positionKey(node.position), node]))
  const stops = selected?.stops || props.stops.map(stop => validPosition(stop.position) ? { snapped: stop.position } : null)
  const stopGroups = new Map()
  stops.forEach((stop, index) => {
    if (!validPosition(stop?.snapped)) return
    const key = positionKey(stop.snapped)
    if (!stopGroups.has(key)) stopGroups.set(key, [])
    stopGroups.get(key).push({ stop, index })
  })
  for (const [key, items] of stopGroups) {
    const first = items.find(item => item.index === 0), last = items.find(item => item.index === stops.length - 1)
    const kind = first ? 'start' : last ? 'end' : 'via'
    const label = first && last ? '起/终' : first ? '起' : last ? '终' : String(items[0].index)
    const stop = items[0].stop
    const node = transfers.get(key)
    const waterStop = stop.mode === 'WATER'
    const marker = L.marker(toLatLng(stop.snapped), { icon: L.divIcon({
      className: `map-stop ${kind}${waterStop ? ' water-stop' : ''}${node ? ' has-transfer' : ''}`,
      html: label + (node ? '<span class="transfer-corner" aria-hidden="true">↔</span>' : ''),
      iconSize: waterStop ? [20, 20] : [28, 28], iconAnchor: waterStop ? [10, 26] : [14, 14],
    }), interactive: !props.interaction, keyboard: !props.interaction, bubblingMouseEvents: false, zIndexOffset: 1000,
      title: node ? '停靠点与换乘节点' : stop.name || label }).addTo(markers)
    if (node) {
      marker.bindPopup(transferPopup(node, selected), { maxWidth: 320 })
        .on('click', () => emit('select-segment', node.links[0].segmentIndex, false))
    } else {
      const tooltip = document.createElement('span')
      tooltip.textContent = stop.name || label
      marker.bindTooltip(tooltip)
    }
  }
  for (const node of nodes) {
    if (stopGroups.has(positionKey(node.position))) continue
    L.marker(toLatLng(node.position), { icon: L.divIcon({ className: 'map-transfer',
      html: '<span aria-hidden="true"><b>↔</b></span>', iconSize: [24, 24], iconAnchor: [12, 12] }),
      interactive: !props.interaction, keyboard: !props.interaction, bubblingMouseEvents: false, zIndexOffset: 200, title: '查看换乘节点' })
      .bindPopup(transferPopup(node, selected), { maxWidth: 320 })
      .on('click', () => emit('select-segment', node.links[0].segmentIndex, false)).addTo(markers)
  }
  for (const stop of selected?.stops || []) {
    if (stop.mode !== 'WATER' && stop.snapKm > .01 && validPosition(stop.requested) && validPosition(stop.snapped)) {
      L.polyline([toLatLng(stop.requested), toLatLng(stop.snapped)], { color: '#64748B', dashArray: '2 5',
        weight: 1.5, opacity: .65, interactive: false }).addTo(markers)
    }
  }
}

function fitSegment() {
  if (!map) return
  const segment = props.routes[props.active]?.segments?.[props.selectedSegment]
  const points = segmentPaths(segment).flat()
  if (points.length) fitPoints(points)
}

function fitPoints(points) {
  map.invalidateSize({ pan: false })
  const size = map.getSize()
  const compact = size.x < 680 || window.matchMedia('(max-width: 820px)').matches
  const workbench = !compact && props.panelOpen ? document.querySelector('.workbench') : null
  const leftClearance = workbench && workbench.offsetWidth > 0 && workbench.offsetWidth < size.x * 0.55
    ? workbench.offsetWidth + 36
    : compact ? 28 : 56
  const topClearance = props.demoMode && !compact ? 128 : 64
  const legend = container.value.parentElement.querySelector('.map-legend')
  const rightClearance = compact ? 44 : Math.max(82, (legend?.offsetWidth || 0) + 32)
  const bottomClearance = compact
    ? Math.min((legend?.offsetHeight || 0) + 42, size.y * 0.32)
    : 52

  map.fitBounds(L.latLngBounds(points.map(toLatLng)), {
    paddingTopLeft: [leftClearance, topClearance],
    paddingBottomRight: [rightClearance, bottomClearance],
    maxZoom: 12, animate: false,
  })
}

function fit() {
  if (!map) return
  const selected = props.routes[props.active]
  const points = selected
    ? routePoints(selected)
    : [...props.stops.flatMap(s => s.position ? [s.position] : []),
      ...props.areas.flatMap(a => a.rings[0].map(([lon, lat]) => ({ lon, lat })))].filter(validPosition)
  if (!points.length) {
    const config = props.config || fallback
    map.setView(config.center, config.zoom)
    return
  }
  fitPoints(points)
}
</script>

<template>
  <div class="map-stage" :class="{ 'map-selecting': interaction, 'has-left-panel': panelOpen && !demoMode }">
    <div ref="container" class="leaflet-host" role="region" aria-label="路线与规避区地图"></div>
    <div class="map-tools" role="group" aria-label="地图操作">
      <button type="button" aria-label="放大地图" title="放大" :disabled="config && zoomLevel >= config.maxZoom" @click="map?.zoomIn()"><Plus :size="18" aria-hidden="true" /></button>
      <button type="button" aria-label="缩小地图" title="缩小" @click="map?.zoomOut()"><Minus :size="18" aria-hidden="true" /></button>
      <button type="button" aria-label="定位当前路线" title="定位路线" @click="fit"><Focus :size="18" aria-hidden="true" /></button>
    </div>
    <div v-if="interaction" class="map-instructions">
      <span role="status">{{ interaction === 'polygon' ? (sketch.length ? '已选 ' + sketch.length + ' 个顶点' : '点击地图添加多边形顶点') : '点击地图设置停靠点' }}</span>
      <template v-if="interaction === 'polygon'">
        <button type="button" :disabled="!sketch.length" @click="emit('undo')" aria-label="撤回顶点"><Undo2 :size="15" aria-hidden="true" /></button>
        <button type="button" class="finish-draw" :disabled="sketch.length < 3" @click="emit('finish')"><Check :size="15" aria-hidden="true" />完成</button>
      </template>
      <button type="button" aria-label="取消地图操作" @click="emit('cancel')"><X :size="16" aria-hidden="true" /></button>
    </div>
    <div class="map-coordinate">
      <span class="coord-source">{{ waterVisible ? '离线底图 · OSM 水面' : tileLabel }}</span>
      <span class="coord-sep" aria-hidden="true">|</span>
      <span class="coord-value">{{ overlayWarning || tileWarning || cursor || 'WGS84' }}</span>
      <span class="coord-zoom">{{ zoomLabel }}</span>
    </div>
    <aside v-if="legendOpen" class="map-legend" aria-label="地图交通方式图例">
      <div class="legend-header">
        <strong>图例</strong>
        <button type="button" class="legend-toggle" aria-label="收起图例" title="收起图例" @click="legendOpen = false"><X :size="13" aria-hidden="true" /></button>
      </div>
      <div class="legend-modes"><ModeKey v-for="mode in TRANSPORT" :key="mode" :mode="mode" /><ModeKey v-if="showTransferKey" mode="TRANSFER" /></div>
      <div class="legend-markers">
        <span><i class="legend-stop start" aria-hidden="true"></i>起点</span>
        <span><i class="legend-stop via" aria-hidden="true"></i>途经点</span>
        <span><i class="legend-stop end" aria-hidden="true"></i>终点</span>
        <span><i class="legend-transfer" aria-hidden="true">↔</i>换乘</span>
      </div>
    </aside>
    <button v-else type="button" class="map-legend-chip" aria-label="展开图例" @click="legendOpen = true">
      <Layers3 :size="14" aria-hidden="true" /> 图例
    </button>
  </div>
</template>
