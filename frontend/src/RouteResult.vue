<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import { AlertCircle, ArrowRight, ChevronDown, Clock3, Download, Leaf, LoaderCircle, MapPinned, Route, Signpost, Wallet } from '@lucide/vue'
import { count, download, duration, MODES, routeGeoJson } from './domain'
import RouteElevation from './RouteElevation.vue'
import ModeKey from './ModeKey.vue'
import { hasNumber, modeStyle, nodeTitle, segmentPaths } from './routeVisuals'

const props = defineProps({ result: Object, stopNames: Array, active: Number, error: String, loading: Boolean, selectedSegment: Number })
const emit = defineEmits(['select', 'select-segment', 'clear-segment'])
const segmentDetails = ref()
const collapsed = ref(false)
watch(() => props.result, () => { collapsed.value = false })
const current = computed(() => props.result?.routes[props.active])
const modes = computed(() => [...new Set(current.value?.segments?.map(segment => segment.mode).filter(Boolean))])
const segments = computed(() => (current.value?.segments || []).map((segment, index) => ({
  segment, index, from: nodeTitle(current.value, segment.from, segment.geometry?.[0]),
  to: nodeTitle(current.value, segment.to, segment.geometry?.at(-1)),
  canLocate: segmentPaths(segment).length > 0,
})))
const vias = computed(() => current.value?.stops.slice(1, -1).map(title) || [])
const warnings = computed(() => props.result?.warnings.filter(s => !s.startsWith('当前使用演示路网')) || [])
const featureNames = { WATER_AREA: '水面路径', BRIDGE: '桥梁', TUNNEL: '隧道', FERRY: '渡轮', LOCK: '船闸', NAVIGABILITY_UNKNOWN: '通航待确认' }
const features = computed(() => current.value?.segments.flatMap(segment =>
  (segment.features || []).map(feature => ({ ...feature, leg: segment.leg, mode: segment.mode }))) || [])
const money = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'CNY', maximumFractionDigits: 2 })

watch(() => props.selectedSegment, async index => {
  if (index == null) return
  await nextTick()
  if (!segmentDetails.value) return
  segmentDetails.value.open = true
  segmentDetails.value.querySelector(`[data-segment-index="${index}"]`)?.scrollIntoView({ block: 'nearest', inline: 'nearest' })
})

function title(stop) {
  return props.stopNames?.[stop?.index] || stop?.name || stop?.nodeId || '节点'
}
</script>

<template>
  <section id="route-results" class="result-pane" :class="{ 'is-empty': !current && !error && !loading, 'is-collapsed': collapsed && current }" aria-labelledby="result-heading">
    <div class="result-heading">
      <h2 id="result-heading">规划结果 <span v-if="current" class="result-count">{{ result.routes.length }} 条路线</span></h2>
      <div v-if="current" class="result-heading-actions">
        <button type="button" class="secondary export" @click="download('route.geojson', routeGeoJson(current, result.dataset), 'application/geo+json')">
          <Download :size="15" aria-hidden="true" /> 导出 GeoJSON
        </button>
        <button type="button" class="secondary collapse-result" :aria-expanded="!collapsed" :title="collapsed ? '展开结果' : '收起结果'" @click="collapsed = !collapsed">
          <ChevronDown :size="15" :class="{ rotated: collapsed }" aria-hidden="true" /> {{ collapsed ? '展开' : '收起' }}
        </button>
      </div>
    </div>
    <p v-if="error" class="result-error" role="alert"><AlertCircle :size="18" aria-hidden="true" />{{ error }}</p>
    <div v-else-if="loading" class="result-empty" role="status"><LoaderCircle class="loading-icon" :size="18" aria-hidden="true" /> 正在搜索可通行路线…</div>
    <div v-else-if="!current" class="result-empty">
      <Route :size="16" aria-hidden="true" /><span>设置起终点后，点击「规划路线」。</span>
    </div>
    <template v-else-if="!collapsed">
      <div v-if="result.routes.length > 1" class="route-tabs" role="group" aria-label="比较路线">
        <button v-for="(route, index) in result.routes" :key="index" type="button" :aria-pressed="active === index" @click="emit('select', index)">
          <strong>{{ index === 0 ? '推荐路线' : '备选路线 ' + index }}</strong>
          <span>{{ duration(route.metrics.minutes) }} · {{ count(route.metrics.km, 1) }} km</span>
        </button>
      </div>
      <div class="itinerary">
        <div class="itinerary-places">
          <strong>{{ title(current.stops[0]) }}</strong><ArrowRight :size="19" aria-label="至" role="img" />
          <strong>{{ title(current.stops.at(-1)) }}</strong>
        </div>
        <p v-if="vias.length" :title="vias.join('、')">途经 {{ vias.slice(0, 2).join('、') }}{{ vias.length > 2 ? ' 等 ' + vias.length + ' 处' : '' }}</p>
      </div>
      <dl class="metrics">
        <div><dt><Clock3 :size="15" aria-hidden="true" />预计用时</dt><dd>{{ duration(current.metrics.minutes) }}</dd></div>
        <div><dt><MapPinned :size="15" aria-hidden="true" />路网距离</dt><dd>{{ count(current.metrics.km, 1) }} <small>km</small></dd></div>
        <div><dt><Wallet :size="15" aria-hidden="true" />预计费用</dt><dd>{{ money.format(current.metrics.price) }}</dd></div>
        <div><dt><Leaf :size="15" aria-hidden="true" />碳排估算</dt><dd>{{ count(current.metrics.carbonKg, 1) }} <small>kg</small></dd></div>
      </dl>
      <details v-if="segments.length" ref="segmentDetails" class="transport-details" open>
        <summary>
          <span>运输路段 <small>{{ segments.length }} 段</small></span>
          <span class="segment-summary-hint">点击路段定位地图 <ChevronDown :size="15" aria-hidden="true" /></span>
        </summary>
        <div v-if="selectedSegment != null" class="segment-tools">
          <span role="status">已突出显示第 {{ selectedSegment + 1 }} 段</span>
          <button type="button" @click="emit('clear-segment')">查看全程</button>
        </div>
        <ol class="transport-segments" aria-label="当前方案运输路段">
          <li v-for="item in segments" :key="item.index">
            <button type="button" class="transport-segment" :data-segment-index="item.index"
              :aria-pressed="selectedSegment === item.index" :disabled="!item.canLocate"
              :aria-label="'定位第 ' + (item.index + 1) + ' 段' + modeStyle(item.segment.mode).name" aria-controls="route-map-workspace"
              @click="emit('select-segment', item.index)">
              <span class="segment-heading">
                <strong>第 {{ item.index + 1 }} 段</strong><ModeKey :mode="item.segment.mode" />
                <small v-if="hasNumber(item.segment.leg)">第 {{ item.segment.leg }} 程</small>
                <span v-if="item.segment.mode === 'TRANSFER'" class="segment-transfer-label">换乘路段</span>
                <span v-if="selectedSegment === item.index" class="segment-selected-label">已选中</span>
              </span>
              <span v-if="item.from || item.to" class="segment-endpoints">
                <span v-if="item.from" :title="item.from"><small>出发</small>{{ item.from }}</span>
                <ArrowRight v-if="item.from && item.to" :size="14" aria-hidden="true" />
                <span v-if="item.to" :title="item.to"><small>到达</small>{{ item.to }}</span>
              </span>
              <span class="segment-metrics">
                <span v-if="hasNumber(item.segment.metrics?.km)">{{ count(item.segment.metrics.km, 2) }} km</span>
                <span v-if="hasNumber(item.segment.metrics?.minutes)"><Clock3 :size="12" aria-hidden="true" />{{ duration(item.segment.metrics.minutes) }}</span>
                <span v-if="!item.canLocate">未返回线路坐标，无法定位</span>
              </span>
            </button>
          </li>
        </ol>
      </details>
      <RouteElevation :segments="current.segments" />
      <details v-if="features.length" class="route-data">
        <summary>
          <span><Signpost :size="16" aria-hidden="true" /> 沿途设施与限制</span>
          <span class="route-data-toggle">{{ count(features.length) }} 段 <ChevronDown :size="15" aria-hidden="true" /></span>
        </summary>
        <ul class="route-features">
          <li v-for="(feature, index) in features" :key="index">
            <strong>{{ featureNames[feature.kind] || feature.kind }} <span v-if="feature.name">{{ feature.name }}</span></strong>
            <span>第 {{ feature.leg }} 程 · {{ MODES[feature.mode].name }} · {{ count(feature.km, 2) }} km</span>
            <span v-if="['BRIDGE', 'TUNNEL'].includes(feature.kind) || feature.heightM != null">
              {{ feature.mode === 'WATER' ? '净空' : '限高' }} {{ feature.heightM == null ? '未知' : count(feature.heightM, 2) + ' m' }}
              · 限重 {{ feature.weightT == null ? '未知' : count(feature.weightT, 2) + ' t' }}
            </span>
            <span v-if="feature.draftM != null">限吃水 {{ count(feature.draftM, 2) }} m</span>
          </li>
        </ul>
      </details>
      <details class="route-detail">
        <summary>
          <span class="mode-keys">
            <ModeKey v-for="mode in modes" :key="mode" :mode="mode" />
          </span>
          <span class="detail-label">路线明细 <ChevronDown :size="16" aria-hidden="true" /></span>
        </summary>
        <div class="detail-content">
          <p>风险值 {{ count(current.metrics.risk, 2) }} · 换乘 {{ current.transfers }} 次 · 规划得分 {{ count(current.score, 2) }} · 搜索 {{ count(result.visitedStates) }} 个状态</p>
          <ol class="detail-stops">
            <li v-for="stop in current.stops" :key="stop.index">
              {{ title(stop) }} · {{ MODES[stop.mode].name }}<span v-if="stop.snapKm > 0.01"> · {{ stop.mode === 'WATER' ? '选点距水面或航道' : '吸附' }} {{ count(stop.snapKm, 2) }} km</span>
            </li>
          </ol>
        </div>
      </details>
      <p v-for="warning in warnings" :key="warning" class="result-warning">{{ warning }}</p>
    </template>
    <span v-if="current" class="visually-hidden" role="status">已找到 {{ result.routes.length }} 条路线，当前路线预计用时 {{ duration(current.metrics.minutes) }}。</span>
  </section>
</template>
