<script setup>
import { computed, ref } from 'vue'
import { ChevronDown, Mountain } from '@lucide/vue'
import { count } from './domain'

const props = defineProps({ segments: { type: Array, required: true } })
const svgRef = ref()
const hoverPoint = ref(null)

const width = 720
const height = 176
const pad = { top: 14, right: 12, bottom: 14, left: 70 }
const plotWidth = width - pad.left - pad.right
const plotHeight = height - pad.top - pad.bottom

const data = computed(() => {
  let distance = 0
  let ascent = 0
  let descent = 0
  let min = Infinity
  let max = -Infinity
  let slope = 0
  const lines = []
  for (const segment of props.segments) {
    const profile = segment.elevation
    if (profile?.samples?.length) {
      const samples = profile.samples
      const sampledKm = samples.at(-1).km
      const scale = sampledKm > 0 ? segment.metrics.km / sampledKm : 0
      lines.push(samples.map(sample => [distance + sample.km * scale, sample.elevationM]))
      ascent += profile.ascentM
      descent += profile.descentM
      min = Math.min(min, profile.minM)
      max = Math.max(max, profile.maxM)
      slope = Math.max(slope, profile.maxSlopePercent)
    }
    distance += segment.metrics.km
  }
  if (!lines.length) return null

  const spread = Math.max(1, max - min)
  const yBottom = height - pad.bottom
  const totalDist = Math.max(1e-6, distance)

  const allPoints = []
  const shapes = lines.map(line => {
    const pts = line.map(([km, elevationM]) => {
      const x = pad.left + (km / totalDist) * plotWidth
      const y = yBottom - ((elevationM - min) / spread) * plotHeight
      const point = { km, elevationM, x, y }
      allPoints.push(point)
      return point
    })
    const polyline = pts.map(p => `${p.x.toFixed(2)},${p.y.toFixed(2)}`).join(' ')
    const area = pts.length >= 2
      ? `${pts[0].x.toFixed(2)},${yBottom.toFixed(2)} ${polyline} ${pts.at(-1).x.toFixed(2)},${yBottom.toFixed(2)}`
      : ''
    return { polyline, area }
  })

  allPoints.sort((a, b) => a.x - b.x)

  const yTicks = [0, 0.5, 1].map(ratio => ({
    y: yBottom - ratio * plotHeight,
    label: count(min + ratio * (max - min)) + 'm',
  }))

  return { min, max, ascent, descent, distance, slope, shapes, allPoints, yTicks, yBottom }
})

const tooltipStyle = computed(() => {
  if (!hoverPoint.value) return {}
  const pct = (hoverPoint.value.x / width) * 100
  const alignRight = pct > 62
  return {
    left: `${pct}%`,
    transform: alignRight ? 'translate(-100%, -4px)' : 'translate(0, -4px)',
  }
})

function onMouseMove(event) {
  if (!svgRef.value || !data.value?.allPoints?.length) return
  const rect = svgRef.value.getBoundingClientRect()
  if (!rect.width) return
  const vx = ((event.clientX - rect.left) / rect.width) * width
  let best = data.value.allPoints[0]
  let bestDiff = Math.abs(best.x - vx)
  for (const pt of data.value.allPoints) {
    const diff = Math.abs(pt.x - vx)
    if (diff < bestDiff) {
      best = pt
      bestDiff = diff
    }
  }
  hoverPoint.value = best
}
</script>

<template>
  <details v-if="data" class="route-data elevation" open>
    <summary>
      <span><Mountain :size="16" aria-hidden="true" /> 高程剖面</span>
      <span class="route-data-toggle">爬升 {{ count(data.ascent) }} m <ChevronDown :size="15" aria-hidden="true" /></span>
    </summary>
    <div class="chart-panel">
      <dl class="elevation-stats">
        <div><dt>累计爬升</dt><dd>{{ count(data.ascent) }} m</dd></div>
        <div><dt>累计下降</dt><dd>{{ count(data.descent) }} m</dd></div>
        <div><dt>海拔范围</dt><dd>{{ count(data.min) }}–{{ count(data.max) }} m</dd></div>
        <div><dt>最大坡度</dt><dd>{{ count(data.slope, 1) }}%</dd></div>
      </dl>

      <div class="elevation-svg-wrap" @mouseleave="hoverPoint = null">
        <div v-if="hoverPoint" class="elevation-tooltip" :style="tooltipStyle" aria-hidden="true">
          <strong>{{ count(hoverPoint.elevationM) }} m</strong>
          <span>{{ count(hoverPoint.km, 1) }} km</span>
        </div>

        <svg ref="svgRef" class="elevation-chart" :viewBox="'0 0 ' + width + ' ' + height" role="img"
          :aria-label="'公路高程剖面，海拔 ' + count(data.min) + ' 至 ' + count(data.max) + ' 米'"
          @mousemove="onMouseMove">
          <defs>
            <linearGradient id="elevation-area-grad" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stop-color="#2563eb" stop-opacity="0.28" />
              <stop offset="100%" stop-color="#2563eb" stop-opacity="0.02" />
            </linearGradient>
          </defs>
          <g class="elevation-grid">
            <template v-for="tick in data.yTicks" :key="tick.label">
              <line :x1="pad.left" :x2="width - pad.right" :y1="tick.y" :y2="tick.y" stroke-dasharray="4 4" />
              <text :x="pad.left - 6" :y="tick.y + 3.5" text-anchor="end">{{ tick.label }}</text>
            </template>
          </g>
          <polygon v-for="(shape, index) in data.shapes" v-show="shape.area" :key="'a-' + index"
            class="elevation-area" :points="shape.area" fill="url(#elevation-area-grad)" />
          <polyline v-for="(shape, index) in data.shapes" :key="'l-' + index"
            class="elevation-line" :points="shape.polyline" />
          <g v-if="hoverPoint" class="elevation-cursor" aria-hidden="true">
            <line :x1="hoverPoint.x" :x2="hoverPoint.x" :y1="pad.top" :y2="data.yBottom" />
            <circle :cx="hoverPoint.x" :cy="hoverPoint.y" r="6" class="cursor-halo" />
            <circle :cx="hoverPoint.x" :cy="hoverPoint.y" r="3.5" class="cursor-dot" />
          </g>
        </svg>
      </div>

      <div class="chart-axis">
        <span>起点 0 km</span>
        <span>悬停查看里程海拔</span>
        <span>{{ count(data.distance, 1) }} km</span>
      </div>
    </div>
  </details>
</template>
