<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import {
  AlertTriangle, ArrowDownUp, ArrowRight, ChevronDown, ChevronRight, Clock3,
  Leaf, LoaderCircle, Map, MapPinned, Minimize2, PanelLeftClose, PanelLeftOpen,
  Plus, Presentation, RefreshCw, RotateCcw, Route, ScanLine, Shield,
  SlidersHorizontal, Sparkles, Trash2, Upload, Wallet,
} from '@lucide/vue'
import AdvancedOptions from './AdvancedOptions.vue'
import RouteMap from './RouteMap.vue'
import RouteResult from './RouteResult.vue'
import StopInput from './StopInput.vue'
import { api, areaFeatures, coordText, count, DEMOS, duration, MODES, OBJECTIVES, readPoint, stopTitle, TRANSPORT } from './domain'

const config = ref(null)
const overview = ref(null)
const configError = ref('')
const result = shallowRef(null)
const error = ref('')
const areaError = ref('')
const loading = ref(false)
const stale = ref(false)
const active = ref(0)
const selectedSegment = ref(null)
const segmentFocusVersion = ref(0)
const fitVersion = ref(0)
const multimodal = ref(false)
const modes = ref(['ROAD'])
const objective = ref('FASTEST')
const alternatives = ref(2)
const picking = ref('')
const sketch = ref([])
const areas = ref([])
const fileInput = ref()
const mapRegion = ref()
const invalidStop = ref(null)
const showData = ref(false)
const panelTab = ref('plan')
const panelCollapsed = ref(false)
const demoMode = ref(false)
const advancedOpen = ref(false)
let nextKey = 0
let planning

const freshOptions = () => ({
  constraints: {}, weights: { minutes: 1, km: 0.2, price: 0.15, carbonKg: 0.4, risk: 15 },
  modeMultipliers: {}, timeMultipliers: {}, snapRadiusKm: {}, classMultipliers: '',
  snapCandidatesPerMode: '', maxAlternativeOverlap: '', transferPenalty: '', snapPenaltyPerKm: '', ascentPenaltyPer100M: '',
})
const form = reactive(freshOptions())
const freshStop = (values = {}) => ({ key: ++nextKey, input: '', place: null, position: null, incomingMode: '', location: null, ...values })
const stops = ref([freshStop(), freshStop()])
const waypointCount = computed(() => stops.value.length - 2)
const legStops = computed(() => stops.value.slice(1))
const demo = computed(() => config.value?.network.dataset === 'DEMO')
const hasOsmRoad = computed(() => config.value?.network.roadEngine === 'GRAPHHOPPER')
const osmRoad = computed(() => hasOsmRoad.value && modes.value.length === 1 && modes.value[0] === 'ROAD')
const strictWater = computed(() => !!config.value?.search.requireMarkedWaterways && !config.value?.search.openWater)
const openWater = computed(() => !!config.value?.search.openWater)
const roadExample = computed(() => config.value?.roadExample || [])
const elevation = computed(() => config.value?.network.elevation && modes.value.includes('ROAD'))
const selectedExample = computed(() => {
  if (modes.value.length !== 1) return []
  return modes.value[0] === 'ROAD' ? roadExample.value : config.value?.modeExamples?.[modes.value[0]] || []
})
const available = computed(() => config.value?.network.modes || [])
const capStops = computed(() => config.value?.search.maxStops ?? 20)
const capAreas = computed(() => config.value?.search.maxAreas ?? 30)
const capVertices = computed(() => config.value?.search.maxAreaVertices ?? 10000)
const mapStops = computed(() => stops.value.map(stop => ({ ...stop, position: stop.position || readPoint(stop.input) })))
const areaVertices = computed(() => areas.value.reduce((sum, area) => sum + area.rings.reduce((n, ring) => n + ring.length, 0), 0))
const ready = computed(() => available.value.length > 0 && modes.value.length > 0 && picking.value !== 'polygon')

const routingStops = computed(() => stops.value.map(({ input, place, incomingMode }) => ({ input, place, incomingMode })))
const stopNames = computed(() => stops.value.map(({ location }) => {
  const name = location?.road?.name || location?.road?.ref || location?.place?.name
  return name ? name + '附近' : ''
}))

const frozenStopNames = ref([])
watch([result, stopNames, stale], () => {
  if (result.value && !stale.value) frozenStopNames.value = [...stopNames.value]
}, { immediate: true })
const displayedStopNames = computed(() => stale.value ? frozenStopNames.value : stopNames.value)

const currentRoute = computed(() => result.value?.routes?.[active.value] || null)
const demoMoney = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY', maximumFractionDigits: 2 })
const demoOriginTitle = computed(() => {
  const s = currentRoute.value?.stops?.[0]
  return displayedStopNames.value?.[s?.index] || s?.name || s?.nodeId || '起点'
})
const demoDestTitle = computed(() => {
  const s = currentRoute.value?.stops?.at(-1)
  return displayedStopNames.value?.[s?.index] || s?.name || s?.nodeId || '终点'
})

const advancedCount = computed(() => {
  let total = 0
  for (const [key, val] of Object.entries(form.constraints)) {
    if (val === '' || val == null || val === false) continue
    if (!elevation.value && key === 'maxSlopePercent') continue
    if (!modes.value.includes('WATER') && ['requireNavigableWater', 'draftM'].includes(key)) continue
    if (osmRoad.value && ['requireAccessible', 'hazardousCargo', 'draftM', 'emissionClass', 'maxTransfers', 'excludedOperators'].includes(key)) continue
    total++
  }
  for (const key of ['transferPenalty', 'snapPenaltyPerKm', 'maxAlternativeOverlap', 'classMultipliers']) {
    if (form[key] !== '' && form[key] != null) total++
  }
  if (elevation.value && form.ascentPenaltyPer100M !== '' && form.ascentPenaltyPer100M != null) total++
  if (!osmRoad.value && form.snapCandidatesPerMode !== '' && form.snapCandidatesPerMode != null) total++
  for (const mapObj of [form.modeMultipliers, form.timeMultipliers, form.snapRadiusKm]) {
    total += Object.values(mapObj).filter(v => v !== '' && v != null).length
  }
  return total
})

const customWeightFields = [['minutes', '时间'], ['km', '距离'], ['price', '费用'], ['carbonKg', '碳排'], ['risk', '风险']]

watch([routingStops, modes, objective, alternatives, form, areas], () => {
  planning?.abort()
  loading.value = false
  stale.value = Boolean(result.value)
  error.value = ''
  invalidStop.value = null
}, { deep: true, flush: 'sync' })

onMounted(load)
onBeforeUnmount(() => planning?.abort())

function selectRoute(index) {
  if (!result.value?.routes?.[index]) return
  active.value = index
  selectedSegment.value = null
  fitVersion.value++
}

function selectSegment(index, focus = true) {
  if (!result.value?.routes?.[active.value]?.segments?.[index]) return
  selectedSegment.value = index
  if (focus) segmentFocusVersion.value++
}

function clearSegment() {
  selectedSegment.value = null
  fitVersion.value++
}

function toggleDemoMode() {
  if (!demoMode.value) cancelPick()
  showData.value = false
  advancedOpen.value = false
  demoMode.value = !demoMode.value
  nextTick(() => { fitVersion.value++ })
}

function exitDemoTo(tab = 'result') {
  demoMode.value = false
  panelCollapsed.value = false
  panelTab.value = tab
  nextTick(() => { fitVersion.value++ })
}

function handleEscape() {
  if (advancedOpen.value) advancedOpen.value = false
  else if (picking.value) cancelPick()
  else if (showData.value) showData.value = false
  else if (demoMode.value) toggleDemoMode()
}

async function load() {
  configError.value = ''
  try {
    config.value = await api('/api/config')
    modes.value = TRANSPORT.filter(mode => available.value.includes(mode)).slice(0, 1)
  } catch (err) {
    configError.value = '后端连接失败。' + err.message
    return
  }
  if (demo.value) {
    try {
      overview.value = await api('/api/map/demo')
    } catch {
      overview.value = null
    }
    loadExample()
    plan()
  } else if (osmRoad.value && roadExample.value.length) {
    alternatives.value = 1
    loadExample()
    plan()
  }
}

function loadExample() {
  if (!demo.value && selectedExample.value.length) {
    stops.value = selectedExample.value.map(place => freshStop({ input: place.name, place, position: place.position }))
    cancelPick()
    fitVersion.value++
    return
  }
  const mode = multimodal.value ? 'MIXED' : modes.value[0]
  const example = DEMOS[mode] || DEMOS.ROAD
  if (mode === 'MIXED') modes.value = ['ROAD', 'RAIL', 'AIR']
  stops.value = example.map(([id, name, specific]) => {
    const position = overview.value?.places.find(place => place.id === 'rd-' + id.split('-')[1])?.position
    return freshStop({ input: name, place: { id, name, mode: specific || mode, position }, position })
  })
  cancelPick()
  fitVersion.value++
}

function updateModes(next) {
  modes.value = next
  for (const stop of stops.value) {
    if (stop.incomingMode && !next.includes(stop.incomingMode)) stop.incomingMode = ''
    if (stop.place && !next.includes(stop.place.mode)) {
      stop.input = stop.position ? coordText(stop.position, 6) : ''
      stop.place = null
    }
  }
}

function toggleMode(mode) {
  if (!multimodal.value) updateModes([mode])
  else if (!modes.value.includes(mode)) updateModes(TRANSPORT.filter(x => x === mode || modes.value.includes(x)))
  else if (modes.value.length > 1) updateModes(modes.value.filter(x => x !== mode))
}

function toggleMultimodal() {
  multimodal.value = !multimodal.value
  if (!multimodal.value && modes.value.length > 1) updateModes([modes.value[0]])
}

function addStop() {
  if (stops.value.length < capStops.value) stops.value.splice(-1, 0, freshStop())
}

function reverseStops() {
  cancelPick()
  const incomingModes = legStops.value.map(stop => stop.incomingMode).reverse()
  stops.value = [...stops.value].reverse().map((stop, index) => ({
    ...stop, incomingMode: index === 0 ? '' : incomingModes[index - 1],
  }))
}

function moveStop(index, delta) {
  const next = index + delta
  if (next > 0 && next < stops.value.length - 1) {
    const list = [...stops.value]
    ;[list[index], list[next]] = [list[next], list[index]]
    stops.value = list
  }
}

function cancelPick() {
  picking.value = ''
  sketch.value = []
}

function selectOnMap(key) {
  if (picking.value === String(key)) cancelPick()
  else { cancelPick(); picking.value = String(key); revealMap() }
}

function revealMap() {
  if (window.matchMedia('(max-width: 820px)').matches) mapRegion.value?.scrollIntoView({ block: 'start' })
}

function onMapClick(position) {
  if (picking.value === 'polygon') {
    if (areaVertices.value + sketch.value.length >= capVertices.value) {
      areaError.value = '已达到规避区顶点数量上限'
      return
    }
    const xy = [position.lon, position.lat]
    if (!sketch.value.some(p => p[0] === xy[0] && p[1] === xy[1])) sketch.value.push(xy)
    return
  }
  const stop = stops.value.find(item => String(item.key) === picking.value)
  if (!stop) return
  Object.assign(stop, { input: coordText(position, 6), place: null, position })
  cancelPick()
  returnToForm('pick-stop-' + stop.key)
}

function returnToForm(id) {
  if (window.matchMedia('(max-width: 820px)').matches) document.getElementById(id)?.focus()
}

function startPolygon() {
  cancelPick()
  areaError.value = ''
  picking.value = 'polygon'
  revealMap()
}

function cancelMapAction() {
  const id = picking.value === 'polygon' ? 'draw-avoidance' : 'pick-stop-' + picking.value
  cancelPick()
  returnToForm(id)
}

function finishPolygon() {
  if (sketch.value.length < 3 || areas.value.length >= capAreas.value) return
  areas.value.push({ key: ++nextKey, name: '规避区 ' + (areas.value.length + 1), policy: 'BLOCK',
    modes: [], penalty: 150, rings: [sketch.value] })
  cancelPick()
  areaError.value = ''
  returnToForm('draw-avoidance')
}

async function importAreas(event) {
  const file = event.target.files[0]
  event.target.value = ''
  if (!file) return
  areaError.value = ''
  try {
    if (file.size > 2_000_000) throw new Error('GeoJSON 文件须小于 2 MB')
    const imported = areaFeatures(JSON.parse(await file.text()))
    const vertices = imported.reduce((total, area) => total + area.rings.reduce((n, ring) => n + ring.length, 0), 0)
    if (imported.length + areas.value.length > capAreas.value || vertices + areaVertices.value > capVertices.value) {
      throw new Error('导入后将超过规避区数量或顶点上限')
    }
    cancelPick()
    areas.value.push(...imported.map((area, i) => ({
      ...area, key: ++nextKey, name: area.name || '规避区 ' + (areas.value.length + i + 1),
    })))
    if (!mapStops.value.some(s => s.position)) fitVersion.value++
  } catch (err) {
    areaError.value = '导入失败。' + err.message
  }
}

function resetAdvanced() {
  const fresh = freshOptions()
  form.constraints = fresh.constraints
  form.modeMultipliers = fresh.modeMultipliers
  form.timeMultipliers = fresh.timeMultipliers
  form.snapRadiusKm = fresh.snapRadiusKm
  form.classMultipliers = ''
  form.snapCandidatesPerMode = ''
  form.maxAlternativeOverlap = ''
  form.transferPenalty = ''
  form.snapPenaltyPerKm = ''
  form.ascentPenaltyPer100M = ''
  if (objective.value === 'CUSTOM') form.weights = fresh.weights
}

function reset() {
  planning?.abort()
  loading.value = false
  result.value = null
  stale.value = false
  error.value = ''
  invalidStop.value = null
  active.value = 0
  selectedSegment.value = null
  panelTab.value = 'plan'
  advancedOpen.value = false
  cancelPick()
  areas.value = []
  areaError.value = ''
  Object.assign(form, freshOptions())
  objective.value = 'FASTEST'
  alternatives.value = hasOsmRoad.value ? 1 : 2
  multimodal.value = false
  modes.value = TRANSPORT.filter(mode => available.value.includes(mode)).slice(0, 1)
  if (demo.value) loadExample()
  else stops.value = [freshStop(), freshStop()]
  fitVersion.value++
}

const supplied = object => Object.fromEntries(Object.entries(object).filter(([, value]) => value !== '' && value != null))
function buildRequest() {
  const constraints = supplied(form.constraints)
  if (!elevation.value) delete constraints.maxSlopePercent
  if (!modes.value.includes('WATER')) {
    delete constraints.requireNavigableWater
    delete constraints.draftM
  }
  if (osmRoad.value) {
    for (const key of ['requireAccessible', 'hazardousCargo', 'draftM', 'emissionClass', 'maxTransfers', 'excludedOperators']) {
      delete constraints[key]
    }
  }
  for (const key of ['excludedEdgeIds', 'excludedClasses', 'excludedOperators', 'excludedTags', 'requiredTags']) {
    if (constraints[key]) constraints[key] = constraints[key].split(/[,，\n]/).map(s => s.trim()).filter(Boolean)
  }
  const classMultipliers = {}
  for (const entry of form.classMultipliers.split(/[,，\n]/).map(s => s.trim()).filter(Boolean)) {
    const fields = entry.split('=').map(s => s.trim())
    if (fields.length !== 2 || !fields[0] || !fields[1] || !Number.isFinite(Number(fields[1]))) {
      throw new Error('线路等级倍率格式应为 等级=数值')
    }
    Object.defineProperty(classMultipliers, fields[0], { value: Number(fields[1]), enumerable: true, configurable: true })
  }
  return {
    stops: stops.value.map((stop, index) => {
      const point = stop.place ? { nodeId: stop.place.id } : readPoint(stop.input)
      if (!point) {
        const label = stopTitle(index, stops.value.length)
        const issue = new Error('请在' + label + '选择地点或输入有效经纬度。')
        issue.stopKey = stop.key
        throw issue
      }
      return point
    }),
    modes: modes.value, objective: objective.value, alternatives: alternatives.value,
    ...(modes.value.length > 1 ? { legModes: legStops.value.map(stop => stop.incomingMode || null) } : {}),
    ...(objective.value === 'CUSTOM' ? { weights: Object.fromEntries(Object.entries(form.weights).map(([k, v]) => [k, Number(v)])) } : {}),
    constraints, preferences: {
      modeMultipliers: supplied(form.modeMultipliers), classMultipliers, timeMultipliers: supplied(form.timeMultipliers),
      ...supplied({ transferPenalty: form.transferPenalty, snapPenaltyPerKm: form.snapPenaltyPerKm,
        ascentPenaltyPer100M: elevation.value ? form.ascentPenaltyPer100M : undefined }),
    },
    snapRadiusKm: supplied(form.snapRadiusKm),
    ...supplied({ snapCandidatesPerMode: osmRoad.value ? undefined : form.snapCandidatesPerMode, maxAlternativeOverlap: form.maxAlternativeOverlap }),
    avoidAreas: areas.value.map(({ key, ...area }) => area),
  }
}

async function plan(fromForm = false) {
  if (!ready.value || loading.value) return
  error.value = ''
  cancelPick()
  let request
  try { request = buildRequest() }
  catch (err) {
    error.value = err.message
    if (err.stopKey != null) {
      invalidStop.value = { key: err.stopKey, message: err.message }
      panelTab.value = 'plan'
      panelCollapsed.value = false
      await nextTick()
      document.getElementById('stop-' + err.stopKey)?.focus()
    }
    return
  }
  planning?.abort()
  const task = new AbortController()
  planning = task
  loading.value = true
  panelTab.value = 'result'
  panelCollapsed.value = false
  try {
    const response = await api('/api/routes', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(request), signal: task.signal,
    })
    if (!task.signal.aborted) {
      result.value = response
      stale.value = false
      active.value = 0
      selectedSegment.value = null
      fitVersion.value++
    }
  } catch (err) {
    if (!task.signal.aborted) error.value = err.message
  } finally {
    if (!task.signal.aborted) loading.value = false
  }
  if (fromForm && !task.signal.aborted && window.matchMedia('(max-width: 820px)').matches) {
    await nextTick()
    if (result.value) revealMap()
    else document.getElementById('route-results')?.scrollIntoView({ block: 'start' })
  }
}
</script>

<template>
  <div class="app-shell" @keydown.esc="handleEscape">
    <a class="skip-link" href="#route-workspace">跳到路线规划</a>
    <header class="topbar">
      <div class="identity">
        <span class="brand-icon" aria-hidden="true"><Route :size="18" :stroke-width="2.1" /></span>
        <div class="identity-copy">
          <h1>多式联运路径规划</h1>
          <span class="identity-sub">China Multimodal Route Console</span>
        </div>
      </div>

      <div class="topbar-actions">
        <div class="dataset-wrap">
          <button class="dataset-chip" type="button" :class="{ demo, offline: !available.length }" :aria-expanded="showData" @click="showData = !showData">
            <i aria-hidden="true"></i>
            <span>{{ demo ? '演示数据' : hasOsmRoad ? 'OSM 公路已接入' : available.length ? '已配置路网' : configError ? '后端未连接' : config ? '路网未配置' : '连接中' }}</span>
            <ChevronDown :size="14" aria-hidden="true" />
          </button>
          <div v-if="showData" class="dataset-popover">
            <strong>数据来源</strong>
            <p v-if="demo">当前线路、费用与碳排均来自内置演示路网。</p>
            <p v-else-if="hasOsmRoad">公路由 GraphHopper 读取 OpenStreetMap 数据。{{ config.network.elevation ? '已接入高程。' : '' }}{{ available.length > 1 ? '其他方式使用已加载的站点和线路。' : '' }}</p>
            <p v-else>{{ available.length ? '当前使用配置文件指定的路网。' : '等待后端加载可用的路网。' }}</p>
            <p v-if="available.length" class="dataset-stats">{{ count(config.network.nodes) }} 个节点 · {{ count(config.network.edges) }} 条图边</p>
          </div>
        </div>

        <button type="button" class="demo-toggle" :aria-pressed="demoMode" @click="toggleDemoMode">
          <Minimize2 v-if="demoMode" :size="15" aria-hidden="true" />
          <Presentation v-else :size="15" aria-hidden="true" />
          <span>{{ demoMode ? '退出演示' : '纯净演示' }}</span>
        </button>
      </div>
    </header>

    <main id="route-workspace" class="workspace" :class="{ 'is-demo-mode': demoMode }" tabindex="-1">
      <section id="route-map-workspace" ref="mapRegion" class="map-workspace" tabindex="-1" aria-label="地图与路线">
        <RouteMap :config="config?.map" :overview="overview" :osm-road="hasOsmRoad" :modes="modes" :stops="mapStops" :areas="areas"
          :sketch="sketch" :interaction="picking" :routes="result?.routes || []" :active="active"
          :fit-version="fitVersion" :selected-segment="selectedSegment" :segment-focus-version="segmentFocusVersion"
          :panel-open="!demoMode && !panelCollapsed" :demo-mode="demoMode"
          @select="selectRoute" @select-segment="selectSegment"
          @map-click="onMapClick" @finish="finishPolygon" @undo="sketch.pop()" @cancel="cancelMapAction" />
      </section>

      <!-- Pure Demo Mode Floating Route Summary -->
      <aside v-if="demoMode" class="demo-overlay" aria-label="演示摘要">
        <div v-if="currentRoute" class="demo-summary-card">
          <div class="demo-summary-head">
            <div class="demo-route-title">
              <span class="demo-badge"><Sparkles :size="12" aria-hidden="true" /> 演示视图</span>
              <strong>{{ demoOriginTitle }}</strong>
              <ArrowRight :size="15" aria-label="至" role="img" />
              <strong>{{ demoDestTitle }}</strong>
            </div>
            <div class="demo-summary-actions">
              <div v-if="result.routes.length > 1" class="demo-route-pills" role="group" aria-label="切换演示路线">
                <button v-for="(_, index) in result.routes" :key="index" type="button"
                  :aria-pressed="active === index" @click="selectRoute(index)">
                  {{ index === 0 ? '推荐' : '备选 ' + index }}
                </button>
              </div>
              <button type="button" class="secondary demo-detail-btn" @click="exitDemoTo('result')">查看详情</button>
            </div>
          </div>
          <dl class="demo-metrics">
            <div><dt><Clock3 :size="13" aria-hidden="true" />用时</dt><dd>{{ duration(currentRoute.metrics.minutes) }}</dd></div>
            <div><dt><MapPinned :size="13" aria-hidden="true" />距离</dt><dd>{{ count(currentRoute.metrics.km, 1) }} km</dd></div>
            <div><dt><Wallet :size="13" aria-hidden="true" />费用</dt><dd>{{ demoMoney.format(currentRoute.metrics.price) }}</dd></div>
            <div><dt><Leaf :size="13" aria-hidden="true" />碳排</dt><dd>{{ count(currentRoute.metrics.carbonKg, 1) }} kg</dd></div>
          </dl>
        </div>
        <div v-else class="demo-empty-pill">
          <span>纯净演示模式 · 暂无已规划路线</span>
          <button type="button" class="secondary demo-detail-btn" @click="exitDemoTo('plan')">去规划路线</button>
        </div>
      </aside>

      <!-- Collapsed Workbench Floating Pill -->
      <button v-if="!demoMode && panelCollapsed" type="button" class="workbench-pill" aria-label="展开规划面板" @click="panelCollapsed = false">
        <PanelLeftOpen :size="16" aria-hidden="true" />
        <span>展开工作台</span>
        <span v-if="loading" class="pill-badge is-loading">规划中</span>
        <span v-else-if="result" class="pill-badge">{{ result.routes.length }} 条路线</span>
      </button>

      <!-- Left Single Floating Workbench -->
      <aside v-show="!demoMode && !panelCollapsed" class="workbench" aria-label="路线规划工作台">
        <header class="workbench-header">
          <div class="workbench-tabs" role="tablist" aria-label="工作台视图">
            <button type="button" role="tab" :aria-selected="panelTab === 'plan'" @click="panelTab = 'plan'">
              规划条件
            </button>
            <button type="button" role="tab" :aria-selected="panelTab === 'result'" @click="panelTab = 'result'">
              <span>规划结果</span>
              <LoaderCircle v-if="loading" class="loading-icon tab-spin" :size="13" aria-hidden="true" />
              <span v-else-if="result" class="tab-badge">{{ result.routes.length }}</span>
              <span v-else-if="error" class="tab-dot-error" aria-hidden="true"></span>
            </button>
          </div>
          <div class="workbench-header-actions">
            <a class="icon-button map-jump" href="#route-map-workspace" title="跳至地图" aria-label="跳至地图"><Map :size="16" aria-hidden="true" /></a>
            <button type="button" class="icon-button collapse-panel-btn" title="收起面板" aria-label="收起面板" @click="panelCollapsed = true">
              <PanelLeftClose :size="17" aria-hidden="true" />
            </button>
          </div>
        </header>

        <div v-if="stale && result" class="stale-banner" role="status">
          <div class="stale-copy">
            <AlertTriangle :size="14" aria-hidden="true" />
            <span>条件已变更，地图仍保留上次路线</span>
          </div>
          <button type="button" class="stale-refresh" :disabled="!ready || loading" @click="plan(true)">
            <RefreshCw :size="12" aria-hidden="true" /> 重新规划
          </button>
        </div>

        <!-- Tab 1: Planning Form -->
        <form v-show="panelTab === 'plan'" class="workbench-form" autocomplete="off" @submit.prevent="plan(true)">
          <div class="sidebar-content">
            <div v-if="configError" class="inline-error" role="alert">
              {{ configError }} <button class="text-button" type="button" @click="load">重试</button>
            </div>
            <p v-else-if="config && !available.length" class="inline-error">请在后端配置文件中填写路网路径。</p>

            <section class="form-section">
              <div class="section-heading">
                <h3>交通方式</h3>
                <label class="switch-label">
                  <input type="checkbox" :checked="multimodal" :disabled="available.length < 2" @change="toggleMultimodal">
                  <span class="switch" aria-hidden="true"></span>允许换乘
                </label>
              </div>
              <div class="mode-options">
                <button v-for="mode in TRANSPORT" :key="mode" type="button" :disabled="!available.includes(mode)"
                  :style="{ '--mode-color': MODES[mode].color }"
                  :aria-pressed="modes.includes(mode)" :title="available.includes(mode) ? undefined : MODES[mode].name + '路网未配置'" @click="toggleMode(mode)">
                  <component :is="MODES[mode].icon" :size="18" :stroke-width="1.9" aria-hidden="true" />
                  <span>{{ MODES[mode].name }}</span>
                </button>
              </div>
              <p v-if="available.length > 0 && available.length < TRANSPORT.length" class="mode-note">灰色方式需配置对应路网。</p>
              <p v-if="modes.includes('AIR') && !demo" class="mode-note">航空按机场间直线规划。</p>
              <p v-if="openWater && modes.includes('WATER')" class="mode-note">可直接在海面或河面选点，路径会绕开陆地、岛屿和规避区。</p>
              <p v-if="strictWater && modes.includes('WATER')" class="mode-note">水路沿已标注航道和渡轮线规划。请选择码头或靠近航道的点。</p>
            </section>

            <section class="form-section">
              <div class="section-heading">
                <h3>停靠点 <small v-if="waypointCount" class="stop-count">{{ waypointCount }} 个途经点</small></h3>
                <div class="heading-tools">
                  <button v-if="demo || selectedExample.length" type="button" class="text-button example-btn" @click="loadExample">
                    {{ demo ? '载入示例' : '载入' + MODES[modes[0]].name + '示例' }}
                  </button>
                  <button type="button" class="icon-button reverse-route" aria-label="反转行程" title="反转行程"
                    :disabled="!stops.some(stop => stop.input.trim())" @click="reverseStops"><ArrowDownUp :size="16" aria-hidden="true" /></button>
                </div>
              </div>
              <div class="stop-list">
                <StopInput v-for="(stop, index) in stops" :key="stop.key" :stop="stop" :index="index" :total="stops.length"
                  :modes="modes" :disabled="!available.length" :picking="picking === String(stop.key)"
                  :error="invalidStop?.key === stop.key ? invalidStop.message : ''"
                  @change="Object.assign(stop, $event)" @locate="stop.location = $event" @pick="selectOnMap(stop.key)" @reorder="moveStop(index, $event)"
                  @remove="picking === String(stop.key) && cancelPick(); stops.splice(index, 1)" />
              </div>
              <button type="button" class="text-button add-point" :disabled="!available.length || stops.length >= capStops" @click="addStop">
                <Plus :size="15" aria-hidden="true" /> 添加途经点
              </button>
              <fieldset v-if="modes.length > 1" class="leg-modes">
                <legend>分程交通方式</legend>
                <label v-for="(stop, index) in legStops" :key="stop.key" class="leg-mode">
                  <span>{{ stopTitle(index, stops.length) }} → {{ stopTitle(index + 1, stops.length) }}</span>
                  <select v-model="stop.incomingMode">
                    <option value="">自动选择</option>
                    <option v-for="mode in modes" :key="mode" :value="mode">{{ MODES[mode].name }}</option>
                  </select>
                </label>
              </fieldset>
            </section>

            <section class="form-section">
              <div class="section-heading"><h3>规避区域</h3><span v-if="areas.length" class="small-count" aria-live="polite">{{ areas.length }} 个</span></div>
              <div class="area-actions">
                <button id="draw-avoidance" class="secondary" type="button" :disabled="!available.length || areas.length >= capAreas" @click="startPolygon">
                  <ScanLine :size="15" aria-hidden="true" /> 绘制区域
                </button>
                <button class="secondary" type="button" :disabled="!available.length || areas.length >= capAreas" @click="fileInput.click()">
                  <Upload :size="14" aria-hidden="true" /> 导入 GeoJSON
                </button>
                <input ref="fileInput" type="file" hidden accept=".geojson,.json,application/geo+json,application/json" @change="importAreas">
              </div>
              <p v-if="areaError" class="inline-error" role="alert">{{ areaError }}</p>
              <div v-for="area in areas" :key="area.key" class="area-row">
                <details>
                  <summary><Shield :size="14" /> <span>{{ area.name || '规避区' }}</span>
                    <small :class="{ soft: area.policy === 'PENALIZE' }">{{ area.policy === 'BLOCK' ? '禁止通行' : '增加成本' }}</small></summary>
                  <div class="area-editor">
                    <label>区域名称<input v-model="area.name" maxlength="80"></label>
                    <label>规避策略<select v-model="area.policy"><option value="BLOCK">禁止通行</option><option value="PENALIZE">增加成本</option></select></label>
                    <label v-if="area.policy === 'PENALIZE'">每条相交边的惩罚<input v-model.number="area.penalty" type="number" min="0" max="1000000" step="any"></label>
                    <div class="checkbox-grid">
                      <label v-for="mode in TRANSPORT" :key="mode"><input v-model="area.modes" type="checkbox" :value="mode">{{ MODES[mode].name }}</label>
                    </div>
                    <p>适用方式留空时，对所有线路生效。</p>
                  </div>
                </details>
                <button class="icon-button delete-area" type="button" :aria-label="'删除' + area.name" @click="areas = areas.filter(a => a.key !== area.key)"><Trash2 :size="15" /></button>
              </div>
            </section>

            <section class="form-section preferences-section">
              <div class="section-heading"><h3>规划偏好</h3></div>
              <div class="field-grid">
                <label>优化目标<select v-model="objective" :disabled="!available.length"><option v-for="(label, key) in OBJECTIVES" :key="key" :value="key">{{ label }}</option></select></label>
                <label>返回路线数<select v-model.number="alternatives" :disabled="!available.length"><option v-for="n in 4" :key="n" :value="n">{{ n }} 条</option></select></label>
              </div>
              <div v-if="objective === 'CUSTOM'" class="field-grid custom-weights">
                <label v-for="[key, label] in customWeightFields" :key="key">权重 · {{ label }}
                  <input v-model.number="form.weights[key]" type="number" min="0" max="1000000" step="any" :disabled="!available.length">
                </label>
              </div>
              <button type="button" class="advanced-launcher" :disabled="!available.length" @click="advancedOpen = true">
                <span class="advanced-launcher-main">
                  <SlidersHorizontal :size="16" aria-hidden="true" />
                  <span>
                    <strong>高级设置</strong>
                    <small>通行限制 · 尺寸载重 · 成本倍率</small>
                  </span>
                </span>
                <span class="advanced-launcher-meta">
                  <span v-if="advancedCount" class="advanced-badge">已设 {{ advancedCount }} 项</span>
                  <span v-else class="advanced-default">默认</span>
                  <ChevronRight :size="15" aria-hidden="true" />
                </span>
              </button>
            </section>
          </div>

          <footer class="sidebar-footer">
            <button class="secondary reset" type="button" @click="reset"><RotateCcw :size="15" aria-hidden="true" /> 重置</button>
            <button class="primary" type="submit" :disabled="!ready || loading" :aria-busy="loading">
              <LoaderCircle v-if="loading" class="loading-icon" :size="17" aria-hidden="true" />
              <Route v-else :size="17" aria-hidden="true" />
              <span>{{ loading ? '规划中…' : (stale && result ? '重新规划' : '规划路线') }}</span>
              <ArrowRight v-if="!loading" :size="16" aria-hidden="true" />
            </button>
          </footer>
        </form>

        <!-- Tab 2: Route Results -->
        <div v-show="panelTab === 'result'" class="workbench-results">
          <RouteResult :result="result" :stop-names="displayedStopNames" :active="active" :selected-segment="selectedSegment"
            :error="invalidStop ? '' : error" :loading="loading" :stale="stale"
            @select="selectRoute" @select-segment="selectSegment" @clear-segment="clearSegment" @go-plan="panelTab = 'plan'" />
        </div>
      </aside>
    </main>

    <AdvancedOptions :open="advancedOpen" :form="form" :objective="objective" :radii="config?.search.defaultSnapKm"
      :osm-road="osmRoad" :elevation="elevation" :water="modes.includes('WATER')" :strict-water="strictWater"
      :disabled="!available.length" @close="advancedOpen = false" @reset-advanced="resetAdvanced" />
  </div>
</template>
