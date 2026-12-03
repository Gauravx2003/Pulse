<template>
  <div class="pl-card">
    <div class="pl-card-head">
      <h3 class="pl-h3">{{ title }}</h3>
      <span v-if="caption" class="pl-caption">{{ caption }}</span>
    </div>
    <div class="rows">
      <div class="pl-heat" :style="gridStyle">
        <span></span>
        <span v-for="day in days" :key="day" class="pl-caption center">{{ day }}</span>
        <span v-if="showAvg" class="pl-caption right">Avg</span>
      </div>
      <template v-if="interactiveCells">
        <div v-for="row in rows" :key="row.id" class="pl-heat" :style="gridStyle">
          <button type="button" class="who who-btn" :aria-label="`Open ${row.name}'s overview`" @click="emit('select', row.id)">
            <span class="pl-avatar">{{ row.initials }}</span>{{ row.name }}
          </button>
          <template v-for="(cell, i) in row.cells" :key="i">
            <button
              v-if="cell.tip"
              type="button"
              :class="['pl-heat-cell', 'cell-btn', cell.label ? 'u0' : heatClass(cell.band)]"
              :aria-label="cell.tip.join('. ')"
              :aria-describedby="tip && tip.row === row.id && tip.index === i ? tipId : undefined"
              @mouseenter="showTip($event, row.id, i, cell.tip)"
              @mouseleave="hideTip"
              @focus="showTip($event, row.id, i, cell.tip)"
              @blur="hideTip"
              @click="hideTip(); emit('cell', { id: row.id, index: i })"
            >{{ cell.label ?? `${cell.value}%` }}</button>
            <span v-else :class="['pl-heat-cell', cell.label ? 'u0' : heatClass(cell.band)]">{{ cell.label ?? `${cell.value}%` }}</span>
          </template>
          <span v-if="showAvg" class="pl-mono right">{{ row.avg }}</span>
        </div>
      </template>
      <template v-else>
        <div
          v-for="row in rows"
          :key="row.id"
          class="pl-heat person"
          :style="gridStyle"
          role="button"
          tabindex="0"
          :aria-label="`Open ${row.name}'s sprint work`"
          @click="emit('select', row.id)"
          @keydown.enter.prevent="emit('select', row.id)"
          @keydown.space.prevent="emit('select', row.id)"
        >
          <span class="who"><span class="pl-avatar">{{ row.initials }}</span>{{ row.name }}</span>
          <span
            v-for="(cell, i) in row.cells"
            :key="i"
            :class="['pl-heat-cell', cell.label ? 'u0' : heatClass(cell.band)]"
          >{{ cell.label ?? `${cell.value}%` }}</span>
          <span v-if="showAvg" class="pl-mono right">{{ row.avg }}</span>
        </div>
      </template>
    </div>
    <Teleport to="body">
      <div v-if="tip" :id="tipId" class="heat-tip" role="tooltip" :style="{ left: `${tip.x}px`, top: `${tip.y}px` }">
        <div v-for="(line, n) in tip.lines" :key="n" :class="n === 0 ? 'tip-head' : 'tip-line'">{{ line }}</div>
      </div>
    </Teleport>
    <div v-if="legend.length" class="legend pl-caption">
      <span v-for="item in legend" :key="item.label" class="legend-item">
        <span :class="['pl-heat-cell', 'swatch', heatClass(item.band)]"></span>{{ item.label }}
      </span>
    </div>
  </div>
</template>

<script setup>
import { computed, ref } from 'vue';
import { heatClass } from './tones.js';

/**
 * TeamHeatmap (reference/3-design-system/components/TeamHeatmap): person x working-day utilization.
 * Every cell prints its value; color is the second cue. Rows are
 * `{ id, name, initials, cells: [{ value, band } | { label: 'Leave' }], avg }`, where `band` and
 * `avg` (working days only) come from the backend. The legend labels carry the configured limits,
 * so they are passed in: `[{ band, label }]` (`band` omitted for Leave). Selecting a row emits
 * `select` with the person id so the screen can open that person's SprintTaskTable.
 *
 * With `interactiveCells`, the name selects the person and each cell that has `tip` (lines of text: a heading,
 * then details) is a button: hovering or focusing it shows the lines as a tooltip, and clicking it emits
 * `cell` with `{ id, index }` so the screen can open that cell's breakdown.
 */
const props = defineProps({
  title: { type: String, required: true },
  caption: { type: String, default: '' },
  days: { type: Array, required: true },
  rows: { type: Array, required: true },
  legend: { type: Array, default: () => [] },
  interactiveCells: { type: Boolean, default: false },
  // false drops the Avg column (the live sprint: its days mix logged load and the forecast, so no average reads right)
  showAvg: { type: Boolean, default: true },
});

const emit = defineEmits(['select', 'cell']);

const tipId = `heat-tip-${Math.random().toString(36).slice(2, 8)}`;

// the tooltip is fixed to the viewport, so the scrolling heatmap card never clips it
const tip = ref(null);

function showTip(event, row, index, lines) {
  const box = event.currentTarget.getBoundingClientRect();
  const below = box.bottom + 8;

  tip.value = {
    row,
    index,
    lines,
    x: Math.max(8, Math.min(box.left + box.width / 2 - 140, window.innerWidth - 288)),
    y: below + 160 > window.innerHeight ? Math.max(8, box.top - 8 - 22 * lines.length) : below,
  };
}

function hideTip() {
  tip.value = null;
}

const gridStyle = computed(() => ({
  gridTemplateColumns: `160px repeat(${props.days.length}, 1fr)${props.showAvg ? ' 72px' : ''}`,
}));
</script>

<style scoped>
.rows {
  display: grid;
  gap: 4px;
}

.center {
  text-align: center;
}

.right {
  text-align: right;
}

.person {
  cursor: pointer;
}

.person:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 2px;
}

.who {
  display: flex;
  gap: var(--space-2);
  align-items: center;
}

.who-btn {
  padding: 0;
  border: 0;
  background: none;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
}

.who-btn:hover {
  text-decoration: underline;
}

.cell-btn {
  border: 0;
  font: inherit;
  cursor: pointer;
}

.who-btn:focus-visible,
.cell-btn:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 2px;
}

.heat-tip {
  position: fixed;
  z-index: 1000;
  width: 280px;
  padding: var(--space-2) var(--space-3);
  border: 1px solid var(--border-strong);
  border-radius: var(--radius-md);
  background: var(--surface-raised);
  color: var(--ink);
  font-size: 12px;
  line-height: 1.5;
  pointer-events: none;
  box-shadow: var(--shadow-pop);
}

.tip-head {
  font-weight: 600;
}

.tip-line {
  overflow: hidden;
  white-space: nowrap;
  text-overflow: ellipsis;
}

.legend {
  display: flex;
  gap: var(--space-3);
  flex-wrap: wrap;
  margin-top: var(--space-3);
}

.legend-item {
  display: flex;
  gap: 6px;
  align-items: center;
}

.swatch {
  width: 28px;
  height: 16px;
}
</style>
