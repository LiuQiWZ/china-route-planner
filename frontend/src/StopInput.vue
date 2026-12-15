<script setup>
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ArrowDown, ArrowUp, Crosshair, MapPin, Search, X } from '@lucide/vue'
import { api, coordText, count, MODES, readPoint, stopTitle } from './domain'

const props = defineProps({
  stop: Object, index: Number, total: Number, modes: Array, picking: Boolean, disabled: Boolean, error: String,
})
const emit = defineEmits(['change', 'pick', 'remove', 'reorder', 'locate'])
const open = ref(false)
const suggestions = ref([])
const pending = ref(false)
const failure = ref('')
const active = ref(-1)
let timer, controller
const inputId = computed(() => 'stop-' + props.stop.key)
const listId = computed(() => inputId.value + '-options')
const kind = computed(() => props.index === 0 ? 'start' : props.index === props.total - 1 ? 'end' : 'via')
const title = computed(() => stopTitle(props.index, props.total))
const coordinates = computed(() => readPoint(props.stop.input))
const shown = computed(() => open.value && !props.stop.place && props.stop.input.trim().length > 0)
const optionCount = computed(() => coordinates.value ? 1 : suggestions.value.length)
const activeId = computed(() => shown.value && active.value >= 0 ? listId.value + '-' + active.value : undefined)

watch([shown, () => props.stop.input, () => props.modes.join(',')], () => {
  clearTimeout(timer)
  controller?.abort()
  suggestions.value = []
  active.value = -1
  failure.value = ''
  pending.value = false
  if (!shown.value || coordinates.value) return
  pending.value = true
  const task = new AbortController()
  controller = task
  timer = setTimeout(async () => {
    try {
      const lists = await Promise.all(props.modes.map(mode => {
        const search = new URLSearchParams({ q: props.stop.input.trim(), mode, limit: '8' })
        return api('/api/nodes?' + search, { signal: task.signal })
      }))
      if (!task.signal.aborted) {
        suggestions.value = Array.from({ length: 8 }, (_, rank) => lists.map(list => list[rank]))
          .flat().filter(Boolean).slice(0, 8)
      }
    } catch (error) {
      if (!task.signal.aborted) failure.value = error.message
    } finally {
      if (!task.signal.aborted) pending.value = false
    }
  }, 180)
})
onBeforeUnmount(() => { clearTimeout(timer); controller?.abort() })

const lookupModes = computed(() => props.modes.join(','))
watch([() => props.stop.position, () => props.stop.place, lookupModes], async ([position, place, modes], _, onCleanup) => {
  if (!position || place || !modes) {
    emit('locate', null)
    return
  }
  const task = new AbortController()
  onCleanup(() => task.abort())
  emit('locate', { loading: true })
  const query = new URLSearchParams({ lon: position.lon, lat: position.lat, modes })
  try {
    const location = await api('/api/map/reverse?' + query, { signal: task.signal })
    if (!task.signal.aborted) emit('locate', location)
  } catch {
    if (!task.signal.aborted) emit('locate', { failed: true })
  }
}, { immediate: true })

const road = computed(() => props.stop.location?.road)
const nearby = computed(() => props.stop.location?.place)
const roadText = computed(() => [...new Set([road.value?.name, road.value?.ref].filter(Boolean))].join(' · '))
const placeTypes = { ROAD: '附近公路节点', RAIL: '附近铁路站点', AIR: '附近机场', WATER: '附近港口' }
const placeType = computed(() => placeTypes[nearby.value?.mode] || '附近地名')

function distance(km) {
  return km < 1 ? count(km * 1000) + ' 米' : count(km, 1) + ' 公里'
}

function select(place) {
  emit('change', { input: place.name || place.id, place, position: place.position })
  open.value = false
}

function acceptPoint() {
  if (!coordinates.value) return
  emit('change', { input: coordText(coordinates.value, 6), place: null, position: coordinates.value })
  open.value = false
}

function clearInput() {
  emit('change', { input: '', place: null, position: null })
  suggestions.value = []
  open.value = false
  document.getElementById(inputId.value)?.focus()
}

function keydown(event) {
  if (event.isComposing || event.keyCode === 229) return
  if (event.key === 'Escape' && shown.value) {
    event.stopPropagation()
    open.value = false
    return
  }
  if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
    if (!props.stop.input.trim() || props.stop.place) return
    event.preventDefault()
    const forward = event.key === 'ArrowDown'
    if (optionCount.value) {
      active.value = active.value < 0 ? (forward ? 0 : optionCount.value - 1)
        : (active.value + (forward ? 1 : -1) + optionCount.value) % optionCount.value
      document.getElementById(activeId.value)?.scrollIntoView({ block: 'nearest' })
    }
    open.value = true
  }
  if (event.key === 'Enter' && shown.value) {
    event.preventDefault()
    if (coordinates.value) acceptPoint()
    else if (suggestions.value.length) select(suggestions.value[Math.max(0, active.value)])
  }
}
</script>

<template>
  <div class="stop-row" :class="kind">
    <div class="stop-dot" aria-hidden="true">{{ kind === 'via' ? index : '' }}</div>
    <div class="stop-main">
      <div class="stop-label">
        <label :for="inputId">{{ title }}</label>
        <div v-if="kind === 'via'" class="stop-actions">
          <button v-if="index > 1" class="icon-button" type="button" :title="'上移' + title"
            :aria-label="'上移' + title" @click="emit('reorder', -1)"><ArrowUp :size="14" aria-hidden="true" /></button>
          <button v-if="index < total - 2" class="icon-button" type="button" :title="'下移' + title"
            :aria-label="'下移' + title" @click="emit('reorder', 1)"><ArrowDown :size="14" aria-hidden="true" /></button>
          <button class="icon-button danger-hover" type="button" :title="'删除' + title"
            :aria-label="'删除' + title" @click="emit('remove')"><X :size="14" aria-hidden="true" /></button>
        </div>
      </div>
      <div class="point-input" :class="{ focused: picking, invalid: error }">
        <input :id="inputId" :name="inputId" :value="stop.input" :disabled="disabled" placeholder="搜索地名或输入经纬度…"
          autocomplete="off" spellcheck="false" role="combobox" :aria-expanded="shown && optionCount > 0"
          aria-autocomplete="list" :aria-controls="shown && optionCount ? listId : undefined" :aria-activedescendant="activeId"
          :aria-invalid="!!error" :aria-describedby="error ? inputId + '-error' : undefined"
          @focus="open = true" @blur="open = false" @keydown="keydown"
          @input="open = true; emit('change', { input: $event.target.value, place: null, position: null })">
        <button v-if="stop.input && !disabled" class="clear-stop" type="button" :title="'清空' + title" :aria-label="'清空' + title"
          @mousedown.prevent @click="clearInput"><X :size="14" aria-hidden="true" /></button>
        <button :id="'pick-' + inputId" class="icon-button pick-button" type="button" :title="'地图选择' + title"
          :aria-label="'地图选择' + title" :aria-pressed="picking" :disabled="disabled" @click="emit('pick')"><Crosshair :size="16" aria-hidden="true" /></button>
      </div>
      <p v-if="error" :id="inputId + '-error'" class="field-error">{{ error }}</p>
      <div v-if="stop.location && !error" class="stop-location" role="status">
        <p v-if="stop.location.loading">正在识别附近地名…</p>
        <p v-else-if="stop.location.failed">地名暂不可用，已保留坐标。</p>
        <template v-else-if="road || nearby">
          <p v-if="road"><MapPin :size="12" aria-hidden="true" /><span>附近道路 <strong>{{ roadText }}</strong><small>距选点 {{ distance(road.distanceKm) }}</small></span></p>
          <p v-if="nearby"><MapPin :size="12" aria-hidden="true" /><span>{{ placeType }} <strong>{{ nearby.name }}</strong><small>距选点 {{ distance(nearby.distanceKm) }}</small></span></p>
        </template>
        <p v-else>附近暂无可识别地名，已保留坐标。</p>
      </div>
      <div v-if="shown" class="place-popover">
        <ul v-if="optionCount" :id="listId" role="listbox" :aria-label="title + '候选地点'">
          <li v-if="coordinates" :id="listId + '-0'" role="option" :aria-selected="active === 0"
            @pointerdown.prevent @click="acceptPoint"><Crosshair :size="15" aria-hidden="true" /><span>使用坐标 {{ coordText(coordinates) }}</span></li>
          <li v-for="(place, i) in suggestions" :id="listId + '-' + i" :key="place.id" role="option"
            :aria-selected="i === active" @pointerdown.prevent @click="select(place)">
            <Search :size="14" aria-hidden="true" />
            <span>{{ place.name || place.id }}</span>
            <small class="place-mode-tag" :style="{ '--mode-color': MODES[place.mode]?.color }">{{ MODES[place.mode]?.name }}</small>
          </li>
        </ul>
        <p v-else role="status">{{ failure || (pending ? '正在查找节点…' : '未找到地点。可输入经度、纬度，或在地图上选点。') }}</p>
      </div>
    </div>
  </div>
</template>
