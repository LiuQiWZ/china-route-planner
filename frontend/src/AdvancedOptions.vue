<script setup>
import { nextTick, ref, watch } from 'vue'
import { RotateCcw, SlidersHorizontal, X } from '@lucide/vue'
import { MODES, TRANSPORT } from './domain'

const props = defineProps({
  open: Boolean,
  form: Object,
  objective: String,
  radii: Object,
  osmRoad: Boolean,
  elevation: Boolean,
  water: Boolean,
  strictWater: Boolean,
  disabled: Boolean,
})
const emit = defineEmits(['close', 'reset-advanced'])
const dialogRef = ref()

watch(() => props.open, async isOpen => {
  if (isOpen) {
    await nextTick()
    dialogRef.value?.focus()
  }
})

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
  <Teleport to="body">
    <div v-if="open" class="modal-backdrop" @click.self="emit('close')" @keydown.esc.stop="emit('close')">
      <section ref="dialogRef" class="modal-dialog" role="dialog" aria-modal="true" aria-labelledby="advanced-modal-title" tabindex="-1">
        <header class="modal-header">
          <div class="modal-title-group">
            <span class="modal-icon" aria-hidden="true"><SlidersHorizontal :size="18" /></span>
            <div>
              <h2 id="advanced-modal-title">高级规划设置</h2>
              <p>精细配置通行限制、载具尺寸约束、过滤规则与路网代价倍率</p>
            </div>
          </div>
          <button type="button" class="icon-button modal-close" aria-label="关闭高级设置" title="关闭" @click="emit('close')">
            <X :size="18" aria-hidden="true" />
          </button>
        </header>

        <div class="modal-body">
          <fieldset class="options-fieldset modal-fieldset" :disabled="disabled">
          <section v-if="objective === 'CUSTOM'" class="modal-section">
            <div class="modal-section-head">
              <h3>自定义优化权重</h3>
              <span>数值越大表示该指标对总代价影响越高</span>
            </div>
            <div class="modal-field-grid cols-5">
              <label v-for="[key, label] in weights" :key="key">
                <span>权重 · {{ label }}</span>
                <input v-model.number="form.weights[key]" type="number" min="0" max="1000000" step="any">
              </label>
            </div>
          </section>

          <section class="modal-section">
            <div class="modal-section-head">
              <h3>通行限制</h3>
              <span>根据当前选择的交通方式自动显示可用约束</span>
            </div>
            <div class="modal-pill-checks">
              <label v-for="[key, label] in (osmRoad ? flags.slice(0, 4) : flags)" :key="key" class="pill-check" :class="{ active: form.constraints[key] }">
                <input v-model="form.constraints[key]" type="checkbox">
                <span>{{ label }}</span>
              </label>
              <label class="pill-check" :class="{ active: form.constraints.avoidBridges }">
                <input v-model="form.constraints.avoidBridges" type="checkbox">
                <span>避开桥梁</span>
              </label>
              <label class="pill-check" :class="{ active: form.constraints.avoidTunnels }">
                <input v-model="form.constraints.avoidTunnels" type="checkbox">
                <span>避开隧道</span>
              </label>
              <label class="pill-check" :class="{ active: form.constraints.requireKnownLimits }"
                title="对已填写限高、限重或吃水的约束，排除相应限值未知的桥隧或航段">
                <input v-model="form.constraints.requireKnownLimits" type="checkbox">
                <span>排除限值未知路段</span>
              </label>
              <label v-if="water && !strictWater" class="pill-check" :class="{ active: form.constraints.requireNavigableWater }">
                <input v-model="form.constraints.requireNavigableWater" type="checkbox">
                <span>仅走标注通航河段</span>
              </label>
            </div>

            <div class="modal-field-grid cols-3">
              <label>
                <span>运输对象</span>
                <select v-model="form.constraints.traveler">
                  <option value="">不限</option>
                  <option value="PASSENGER">客运</option>
                  <option value="FREIGHT">货运</option>
                </select>
              </label>
              <label v-for="[key, label, min = 0.001, max, step = 'any'] in limits.filter(([key]) => (water || key !== 'draftM') && (!osmRoad || !['emissionClass', 'maxTransfers'].includes(key)))" :key="key">
                <span>{{ label }}</span>
                <input v-model.number="form.constraints[key]" type="number" :min="min" :max="max" :step="step" placeholder="不限">
              </label>
              <label v-if="elevation">
                <span>公路最大坡度（%）</span>
                <input v-model.number="form.constraints.maxSlopePercent" type="number" min="0" max="100" step="any" placeholder="不限">
              </label>
            </div>
          </section>

          <section class="modal-section">
            <div class="modal-section-head">
              <h3>标签与路网过滤</h3>
              <span>多个值请用英文或中文逗号分隔</span>
            </div>
            <div class="modal-field-grid cols-2">
              <label v-for="[key, label] in (osmRoad ? lists.filter(([key]) => key !== 'excludedOperators') : lists)" :key="key">
                <span>{{ label }}</span>
                <input v-model="form.constraints[key]" placeholder="多个值用逗号分隔">
              </label>
            </div>
          </section>

          <section class="modal-section">
            <div class="modal-section-head">
              <h3>成本与吸附参数</h3>
              <span>调节换乘、爬升、节点吸附半径与备选路线差异度</span>
            </div>
            <div class="modal-field-grid cols-3">
              <label v-if="!osmRoad">
                <span>换乘惩罚</span>
                <input v-model.number="form.transferPenalty" type="number" min="0" max="1000000" step="any" placeholder="15">
              </label>
              <label v-if="elevation">
                <span>每百米爬升惩罚</span>
                <input v-model.number="form.ascentPenaltyPer100M" type="number" min="0" max="1000000" step="any" placeholder="0">
              </label>
              <label>
                <span>吸附惩罚 / km</span>
                <input v-model.number="form.snapPenaltyPerKm" type="number" min="0" max="1000000" step="any" placeholder="10">
              </label>
              <label v-if="!osmRoad">
                <span>吸附候选 / 方式</span>
                <input v-model.number="form.snapCandidatesPerMode" type="number" min="1" max="12" step="1" placeholder="3">
              </label>
              <label>
                <span>备选最大重合度</span>
                <input v-model.number="form.maxAlternativeOverlap" type="number" min="0" max="1" step="any" placeholder="0.8">
              </label>
            </div>

            <div class="modal-multiplier-card">
              <div class="multiplier-grid">
                <span class="mult-head">方式</span>
                <span class="mult-head">吸附半径 (km)</span>
                <span class="mult-head">成本倍率</span>
                <span class="mult-head">时间倍率</span>
                <template v-for="mode in (osmRoad ? ['ROAD'] : [...TRANSPORT, 'TRANSFER'])" :key="mode">
                  <label class="mult-mode">
                    <i class="mult-dot" :style="{ background: MODES[mode].color }" aria-hidden="true"></i>
                    {{ MODES[mode].name }}
                  </label>
                  <input v-if="mode !== 'TRANSFER'" v-model.number="form.snapRadiusKm[mode]" :aria-label="MODES[mode].name + '吸附半径'"
                    type="number" min="0" max="300" step="any" :placeholder="String(radii?.[mode] ?? 5)">
                  <span v-else class="mult-dash">—</span>
                  <input v-model.number="form.modeMultipliers[mode]" :aria-label="MODES[mode].name + '成本倍率'" type="number" min="0.01" max="100" step="any" placeholder="1">
                  <input v-model.number="form.timeMultipliers[mode]" :aria-label="MODES[mode].name + '时间倍率'" type="number" min="0.01" max="100" step="any" placeholder="1">
                </template>
              </div>
            </div>

            <label class="stacked-field modal-class-mult">
              <span>线路等级成本倍率</span>
              <input v-model="form.classMultipliers" :placeholder="osmRoad ? 'motorway=0.8, primary=1.2' : 'expressway=0.8, national=1.2'">
            </label>
          </section>
          </fieldset>
        </div>

        <footer class="modal-footer">
          <button type="button" class="secondary" :disabled="disabled" @click="emit('reset-advanced')">
            <RotateCcw :size="15" aria-hidden="true" /> 清空高级设置
          </button>
          <button type="button" class="primary modal-done" @click="emit('close')">
            完成设置
          </button>
        </footer>
      </section>
    </div>
  </Teleport>
</template>
