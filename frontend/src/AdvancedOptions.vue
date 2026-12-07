<script setup>
import { ChevronDown, SlidersHorizontal } from '@lucide/vue'
import { MODES, TRANSPORT } from './domain'

defineProps({ form: Object, objective: String, radii: Object, osmRoad: Boolean, elevation: Boolean, water: Boolean, strictWater: Boolean, disabled: Boolean })

const flags = [
  ['avoidTolls', '避开收费'], ['avoidHighways', '避开高速'], ['avoidFerries', '避开轮渡'],
  ['avoidUnpaved', '避开未铺装'], ['requireAccessible', '要求无障碍'], ['hazardousCargo', '危险品运输'],
]
const limits = [
  ['heightM', '高度（米）'], ['widthM', '宽度（米）'], ['lengthM', '长度（米）'],
  ['weightT', '总重（吨）'], ['axleT', '轴重（吨）'], ['draftM', '吃水（米）'],
  ['emissionClass', '排放等级', 0, 100, 1], ['maxEdgeRisk', '单边最大风险', 0],
  ['maxTransfers', '最多换乘次数', 0, 32, 1],
]
const lists = [
  ['excludedEdgeIds', '排除边 ID'], ['excludedClasses', '排除线路等级'], ['excludedOperators', '排除运营方'],
  ['excludedTags', '排除标签'], ['requiredTags', '必需标签'],
]
const weights = [['minutes', '时间'], ['km', '距离'], ['price', '费用'], ['carbonKg', '碳排'], ['risk', '风险']]
</script>

<template>
  <fieldset class="options-fieldset" :disabled="disabled">
    <div v-if="objective === 'CUSTOM'" class="field-grid custom-weights">
    <label v-for="[key, label] in weights" :key="key">权重 · {{ label }}
      <input v-model.number="form.weights[key]" type="number" min="0" max="1000000" step="any">
    </label>
  </div>
  <details class="advanced">
    <summary><SlidersHorizontal :size="16" /> 高级设置 <ChevronDown class="chevron" :size="15" /></summary>
    <div class="advanced-content">
      <h4>通行限制</h4>
      <div class="checkbox-grid">
        <label v-for="[key, label] in (osmRoad ? flags.slice(0, 4) : flags)" :key="key"><input v-model="form.constraints[key]" type="checkbox"> {{ label }}</label>
        <label><input v-model="form.constraints.avoidBridges" type="checkbox"> 避开桥梁</label>
        <label><input v-model="form.constraints.avoidTunnels" type="checkbox"> 避开隧道</label>
        <label title="对已填写限高、限重或吃水的约束，排除相应限值未知的桥隧或航段"><input v-model="form.constraints.requireKnownLimits" type="checkbox"> 排除限值未知路段</label>
        <label v-if="water && !strictWater"><input v-model="form.constraints.requireNavigableWater" type="checkbox"> 仅走标注通航河段</label>
      </div>
      <div class="field-grid">
        <label>运输对象<select v-model="form.constraints.traveler">
          <option value="">不限</option><option value="PASSENGER">客运</option><option value="FREIGHT">货运</option>
        </select></label>
        <label v-for="[key, label, min = 0.001, max, step = 'any'] in limits.filter(([key]) => (water || key !== 'draftM') && (!osmRoad || !['emissionClass', 'maxTransfers'].includes(key)))" :key="key">{{ label }}
          <input v-model.number="form.constraints[key]" type="number" :min="min" :max="max" :step="step" placeholder="不限">
        </label>
        <label v-if="elevation">公路最大坡度（%）<input v-model.number="form.constraints.maxSlopePercent" type="number" min="0" max="100" step="any" placeholder="不限"></label>
      </div>
      <label v-for="[key, label] in (osmRoad ? lists.filter(([key]) => key !== 'excludedOperators') : lists)" :key="key" class="stacked-field">{{ label }}
        <input v-model="form.constraints[key]" placeholder="多个值用逗号分隔">
      </label>

      <h4>成本与吸附</h4>
      <div class="field-grid">
        <label v-if="!osmRoad">换乘惩罚<input v-model.number="form.transferPenalty" type="number" min="0" max="1000000" step="any" placeholder="15"></label>
        <label v-if="elevation">每百米爬升惩罚<input v-model.number="form.ascentPenaltyPer100M" type="number" min="0" max="1000000" step="any" placeholder="0"></label>
        <label>吸附惩罚 / km<input v-model.number="form.snapPenaltyPerKm" type="number" min="0" max="1000000" step="any" placeholder="10"></label>
        <label v-if="!osmRoad">吸附候选 / 方式<input v-model.number="form.snapCandidatesPerMode" type="number" min="1" max="12" step="1" placeholder="3"></label>
        <label>备选最大重合度<input v-model.number="form.maxAlternativeOverlap" type="number" min="0" max="1" step="any" placeholder="0.8"></label>
      </div>
      <div class="multiplier-grid">
        <span>方式</span><span>吸附 km</span><span>成本倍率</span><span>时间倍率</span>
        <template v-for="mode in (osmRoad ? ['ROAD'] : [...TRANSPORT, 'TRANSFER'])" :key="mode">
          <label>{{ MODES[mode].name }}</label>
          <input v-if="mode !== 'TRANSFER'" v-model.number="form.snapRadiusKm[mode]" :aria-label="MODES[mode].name + '吸附半径'"
            type="number" min="0" max="300" step="any" :placeholder="String(radii?.[mode] ?? 5)">
          <span v-else>—</span>
          <input v-model.number="form.modeMultipliers[mode]" :aria-label="MODES[mode].name + '成本倍率'" type="number" min="0.01" max="100" step="any" placeholder="1">
          <input v-model.number="form.timeMultipliers[mode]" :aria-label="MODES[mode].name + '时间倍率'" type="number" min="0.01" max="100" step="any" placeholder="1">
        </template>
      </div>
      <label class="stacked-field">线路等级成本倍率
        <input v-model="form.classMultipliers" :placeholder="osmRoad ? 'motorway=0.8, primary=1.2' : 'expressway=0.8, national=1.2'">
      </label>
    </div>
  </details>
  </fieldset>
</template>
