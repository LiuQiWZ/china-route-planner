<script setup>
import { computed } from 'vue'
import { ChevronDown, Mountain } from '@lucide/vue'
import { count } from './domain'

const props = defineProps({ segments: { type: Array, required: true } })
const width = 720
const height = 155
const padding = 9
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
    if (profile?.samples.length) {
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
  const paths = lines.map(line => line.map(([km, elevation]) => {
    const x = padding + (km / Math.max(1e-6, distance)) * (width - 2 * padding)
    const y = height - padding - (elevation - min) / spread * (height - 2 * padding)
    return x.toFixed(2) + ',' + y.toFixed(2)
  }).join(' '))
  return { min, max, ascent, descent, distance, slope, paths }
})
</script>

<template>
  <details v-if="data" class="route-data elevation">
    <summary>
      <span><Mountain :size="16" aria-hidden="true" /> 高程剖面</span>
      <span class="route-data-toggle">爬升 {{ count(data.ascent) }} m <ChevronDown :size="15" aria-hidden="true" /></span>
    </summary>
    <div class="chart-panel">
      <dl class="elevation-stats">
        <div><dt>累计爬升</dt><dd>{{ count(data.ascent) }} m</dd></div>
        <div><dt>累计下降</dt><dd>{{ count(data.descent) }} m</dd></div>
        <div><dt>海拔范围</dt><dd>{{ count(data.min) }}–{{ count(data.max) }} m</dd></div>
        <div><dt>最大估算坡度</dt><dd>{{ count(data.slope, 1) }}%</dd></div>
      </dl>
      <svg class="elevation-chart" :viewBox="'0 0 ' + width + ' ' + height" role="img"
        :aria-label="'公路高程剖面，海拔 ' + count(data.min) + ' 至 ' + count(data.max) + ' 米'">
        <line v-for="y in [9, 55, 100, 146]" :key="y" :x1="padding" :x2="width - padding" :y1="y" :y2="y" />
        <polyline v-for="(points, index) in data.paths" :key="index" :points="points" />
      </svg>
      <div class="chart-axis"><span>0 km</span><span>{{ count(data.distance, 1) }} km</span></div>
    </div>
  </details>
</template>
