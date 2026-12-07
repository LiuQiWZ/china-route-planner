<script setup>
import { computed } from 'vue'
import { MODES } from './domain'
import { modeStyle } from './routeVisuals'

const props = defineProps({ mode: String })
const style = computed(() => modeStyle(props.mode))
</script>

<template>
  <span class="transport-key" :style="{ '--transport-color': style.color }" :title="style.name + (style.lineName ? ' · ' + style.lineName : '')">
    <component v-if="MODES[mode]?.icon" :is="MODES[mode].icon" :size="14" aria-hidden="true" />
    <svg class="transport-swatch" viewBox="0 0 34 10" aria-hidden="true">
      <line x1="1" y1="5" x2="33" y2="5" :stroke-dasharray="style.dashArray" />
    </svg>
    <span>{{ style.name }}</span>
  </span>
</template>
