<script setup>
import { computed, nextTick, ref, watch } from 'vue'
import {
  AlertCircle, ArrowRight, ChevronDown, Clock3, Download, Leaf,
  LoaderCircle, MapPinned, Route, Signpost, Sparkles, Wallet,
} from '@lucide/vue'
import { count, download, duration, MODES, routeGeoJson } from './domain'
import RouteElevation from './RouteElevation.vue'
import ModeKey from './ModeKey.vue'
import { hasNumber, modeStyle, nodeTitle, segmentPaths } from './routeVisuals'

const props = defineProps({
  result: Object,
  stopNames: Array,
  active: Number,
  error: String,
  loading: Boolean,
  selectedSegment: Number,
  stale: Boolean,
})
const emit = defineEmits(['select', 'select-segment', 'clear-segment', 'go-plan'])
const segmentDetails = ref()

const current = computed(() => props.result?.routes?.[props.active])
const primary = computed(() => props.result?.routes?.[0])
const modes = computed(() => [...new Set(current.value?.segments?.map(segment => segment.mode).filter(Boolean))])

const segments = computed(() => {
  const list = current.value?.segments || []
  const totalMinutes = current.value?.metrics?.minutes || 0
  const totalKm = current.value?.metrics?.km || 0
  return list.map((segment, index) => {
    const mins = hasNumber(segment.metrics?.minutes) ? segment.metrics.minutes : 0
    const km = hasNumber(segment.metrics?.km) ? segment.metrics.km : 0
    const rawShare = totalMinutes > 0 ? (mins / totalMinutes) * 100 : totalKm > 0 ? (km / totalKm) * 100 : 0
    const sharePercent = Math.min(100, Math.max(4, Math.round(rawShare)))
    return {
      segment,
      index,
      style: modeStyle(segment.mode),
      from: nodeTitle(current.value, segment.from, segment.geometry?.[0]),
      to: nodeTitle(current.value, segment.to, segment.geometry?.at(-1)),
      canLocate: segmentPaths(segment).length > 0,
      sharePercent,
    }
  })
})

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

function routeDelta(route, index) {
  if (index === 0 || !primary.value) return null
  const diffMin = Math.round(route.metrics.minutes - primary.value.metrics.minutes)
  if (diffMin !== 0) {
    return {
      text: (diffMin > 0 ? '+' : '-') + duration(Math.abs(diffMin)),
      tone: diffMin < 0 ? 'faster' : 'slower',
    }
  }
  const diffKm = route.metrics.km - primary.value.metrics.km
  if (Math.abs(diffKm) >= 0.1) {
    return {
      text: (diffKm > 0 ? '+' : '-') + count(Math.abs(diffKm), 1) + ' km',
      tone: diffKm < 0 ? 'faster' : 'slower',
    }
  }
  return { text: '耗时相近', tone: 'neutral' }
}
</script>

<template>
  <section id="route-results" class="result-pane" :class="{ 'is-stale': stale && current, 'is-refreshing': loading && current }" aria-labelledby="result-heading">
    <div v-if="loading && current" class="result-refreshing" role="status">
      <LoaderCircle class="loading-icon" :size="15" aria-hidden="true" />
      <span>正在重新搜索路线…</span>
    </div>

    <div v-if="error" class="result-state-box is-error" role="alert">
      <div class="result-error-inner">
        <AlertCircle :size="18" aria-hidden="true" />
        <div>
          <strong>规划未成功</strong>
          <p>{{ error }}</p>
        </div>
      </div>
      <button type="button" class="secondary" @click="emit('go-plan')">返回调整条件</button>
    </div>

    <div v-else-if="loading && !current" class="result-state-box is-loading" role="status">
      <LoaderCircle class="loading-icon" :size="22" aria-hidden="true" />
      <strong>正在搜索可通行路线…</strong>
      <p>正在结合路网拓扑与约束条件计算最优路径</p>
    </div>

    <div v-else-if="!current" class="result-state-box is-empty">
      <span class="empty-icon-wrap" aria-hidden="true"><Route :size="22" /></span>
      <strong>尚未生成路线方案</strong>
      <p>设置起终点与交通方式后，点击「规划路线」即可查看行程详情与高程剖面。</p>
      <button type="button" class="secondary" @click="emit('go-plan')">前往设置条件</button>
    </div>

    <template v-if="current">
      <div class="result-heading">
        <div class="result-heading-title">
          <h2 id="result-heading">方案详情</h2>
          <span class="result-count">{{ result.routes.length }} 条路线</span>
        </div>
        <button type="button" class="secondary export" @click="download('route.geojson', routeGeoJson(current, result.dataset), 'application/geo+json')">
          <Download :size="14" aria-hidden="true" /> 导出 GeoJSON
        </button>
      </div>

      <div v-if="result.routes.length > 1" class="route-tabs" role="group" aria-label="比较路线">
        <button v-for="(route, index) in result.routes" :key="index" type="button" :aria-pressed="active === index" @click="emit('select', index)">
          <div class="route-tab-top">
            <strong class="route-tab-name">
              <Sparkles v-if="index === 0" :size="12" aria-hidden="true" />
              {{ index === 0 ? '推荐路线' : '备选路线 ' + index }}
            </strong>
            <span v-if="routeDelta(route, index)" class="route-delta" :class="routeDelta(route, index).tone">
              {{ routeDelta(route, index).text }}
            </span>
          </div>
          <span class="route-tab-meta">{{ duration(route.metrics.minutes) }} · {{ count(route.metrics.km, 1) }} km</span>
        </button>
      </div>

      <div class="itinerary-card">
        <div class="itinerary-places">
          <strong>{{ title(current.stops[0]) }}</strong>
          <ArrowRight :size="17" aria-label="至" role="img" />
          <strong>{{ title(current.stops.at(-1)) }}</strong>
        </div>
        <div class="itinerary-tags">
          <span class="itinerary-pill">{{ current.transfers > 0 ? '换乘 ' + current.transfers + ' 次' : '直达方案' }}</span>
          <span v-if="vias.length" class="itinerary-via" :title="vias.join('、')">
            途经 {{ vias.slice(0, 2).join('、') }}{{ vias.length > 2 ? ' 等 ' + vias.length + ' 处' : '' }}
          </span>
        </div>
      </div>

      <dl class="metrics">
        <div class="metric-card">
          <dt><span class="metric-icon time" aria-hidden="true"><Clock3 :size="13" /></span>预计用时</dt>
          <dd>{{ duration(current.metrics.minutes) }}</dd>
        </div>
        <div class="metric-card">
          <dt><span class="metric-icon dist" aria-hidden="true"><MapPinned :size="13" /></span>路网距离</dt>
          <dd>{{ count(current.metrics.km, 1) }} <small>km</small></dd>
        </div>
        <div class="metric-card">
          <dt><span class="metric-icon cost" aria-hidden="true"><Wallet :size="13" /></span>预计费用</dt>
          <dd>{{ money.format(current.metrics.price) }}</dd>
        </div>
        <div class="metric-card">
          <dt><span class="metric-icon carbon" aria-hidden="true"><Leaf :size="13" /></span>碳排估算</dt>
          <dd>{{ count(current.metrics.carbonKg, 1) }} <small>kg</small></dd>
        </div>
      </dl>

      <details v-if="segments.length" ref="segmentDetails" class="transport-details" open>
        <summary>
          <span>运输时间轴 <small>{{ segments.length }} 段</small></span>
          <span class="segment-summary-hint">点击路段定位地图 <ChevronDown :size="15" aria-hidden="true" /></span>
        </summary>
        <div v-if="selectedSegment != null" class="segment-tools">
          <span role="status">已突出显示第 {{ selectedSegment + 1 }} 段</span>
          <button type="button" @click="emit('clear-segment')">查看全程</button>
        </div>
        <ol class="timeline-segments" aria-label="当前方案运输路段">
          <li v-for="item in segments" :key="item.index" class="timeline-item"
            :class="{ 'is-transfer': item.segment.mode === 'TRANSFER', 'is-selected': selectedSegment === item.index }"
            :style="{ '--seg-color': item.style.color }">
            <div class="timeline-gutter" aria-hidden="true">
              <span class="timeline-node">
                <component v-if="MODES[item.segment.mode]?.icon" :is="MODES[item.segment.mode].icon" :size="12" />
              </span>
            </div>
            <button type="button" class="transport-segment" :data-segment-index="item.index"
              :aria-pressed="selectedSegment === item.index" :disabled="!item.canLocate"
              :aria-label="'定位第 ' + (item.index + 1) + ' 段' + item.style.name" aria-controls="route-map-workspace"
              @click="emit('select-segment', item.index)">
              <span class="segment-heading">
                <strong>第 {{ item.index + 1 }} 段</strong>
                <ModeKey :mode="item.segment.mode" />
                <small v-if="hasNumber(item.segment.leg)">第 {{ item.segment.leg }} 程</small>
                <span v-if="item.segment.mode === 'TRANSFER'" class="segment-transfer-label">换乘衔接</span>
                <span v-if="selectedSegment === item.index" class="segment-selected-label">已定位</span>
              </span>
              <span v-if="item.from || item.to" class="segment-endpoints">
                <span v-if="item.from" :title="item.from"><small>起</small>{{ item.from }}</span>
                <ArrowRight v-if="item.from && item.to" :size="13" aria-hidden="true" />
                <span v-if="item.to" :title="item.to"><small>至</small>{{ item.to }}</span>
              </span>
              <span class="segment-metrics">
                <span v-if="hasNumber(item.segment.metrics?.km)">{{ count(item.segment.metrics.km, 2) }} km</span>
                <span v-if="hasNumber(item.segment.metrics?.minutes)"><Clock3 :size="12" aria-hidden="true" />{{ duration(item.segment.metrics.minutes) }}</span>
                <span v-if="!item.canLocate" class="segment-noloc">未返回坐标，无法定位</span>
              </span>
              <span class="segment-share-track" aria-hidden="true">
                <span class="segment-share-fill" :style="{ width: item.sharePercent + '%' }"></span>
              </span>
            </button>
          </li>
        </ol>
      </details>

      <RouteElevation :segments="current.segments" />

      <details v-if="features.length" class="route-data">
        <summary>
          <span><Signpost :size="16" aria-hidden="true" /> 沿途设施与限制</span>
          <span class="route-data-toggle">{{ count(features.length) }} 处 <ChevronDown :size="15" aria-hidden="true" /></span>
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
          <span class="detail-label">路线明细 <ChevronDown :size="15" aria-hidden="true" /></span>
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
