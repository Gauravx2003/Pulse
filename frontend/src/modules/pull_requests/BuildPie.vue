<script setup>
// A donut of one whole split into a few parts (Build health: excluded failures by reason, counted breaks by person).
// - Slices take the categorical tokens series-1..8 in a fixed order, from the item's `slot` (so a colour follows its
//   entity, not its rank); the palette is validated on surface-raised in both themes.
// - Hovering or focusing a slice grows it a little and shows a tooltip with its label, count and share; the legend
//   beside the ring always shows every label and count, so nothing depends on colour or hover alone.
// - A slice with an `id` is clickable (Enter too) and emits `select`.
// - Parts with a zero count stay in the legend and get no slice.
// - `format` writes a count and the total (hours as "12.5 h"); whole counts are shown as they are by default.
// - `shares` adds each part's share of the whole to the legend ("7%", or "7% of effort" with `shareSuffix`), for a
//   chart whose percentages must be readable without hovering (the PODs effort distribution). Off by default.
import { computed, ref } from 'vue';

const props = defineProps({
  /** [{ key, label, count, slot (0-7), id? }] in legend order. */
  items: { type: Array, required: true },
  /** The accessible name of the chart, e.g. "Excluded failures by reason". */
  label: { type: String, required: true },
  /** The word under the total in the middle, e.g. "excluded". */
  unit: { type: String, default: '' },
  /** Shown instead of the ring while every count is zero. */
  emptyText: { type: String, default: 'Nothing in this period.' },
  /** Writes a count or the total, e.g. hours as "12.5 h". */
  format: { type: Function, default: (n) => String(n) },
  /** Shows each part's share of the whole in the legend. */
  shares: { type: Boolean, default: false },
  /** Written after a legend share, e.g. "of effort". */
  shareSuffix: { type: String, default: '' },
});

const emit = defineEmits(['select']);

const SIZE = 200;
const C = SIZE / 2;
const OUTER = 84;
const INNER = 54;

const total = computed(() => props.items.reduce((sum, i) => sum + (Number(i.count) || 0), 0));

function point(radius, angle) {
  return [C + radius * Math.sin(angle), C - radius * Math.cos(angle)];
}

/** The ring segment from angle a0 to a1 (radians, clockwise from 12 o'clock). */
function arc(a0, a1) {
  // a whole ring is two half rings: one arc cannot start and end at the same point
  if (a1 - a0 >= Math.PI * 2 - 1e-6) {
    return `${arc(0, Math.PI)} ${arc(Math.PI, Math.PI * 2)}`;
  }

  const large = a1 - a0 > Math.PI ? 1 : 0;
  const [x0, y0] = point(OUTER, a0);
  const [x1, y1] = point(OUTER, a1);
  const [x2, y2] = point(INNER, a1);
  const [x3, y3] = point(INNER, a0);

  return `M ${x0} ${y0} A ${OUTER} ${OUTER} 0 ${large} 1 ${x1} ${y1} L ${x2} ${y2} A ${INNER} ${INNER} 0 ${large} 0 ${x3} ${y3} Z`;
}

const slices = computed(() => {
  let angle = 0;

  return props.items
    .filter((i) => Number(i.count) > 0)
    .map((i) => {
      const sweep = (Number(i.count) / total.value) * Math.PI * 2;
      const slice = { ...i, d: arc(angle, angle + sweep), share: Math.round((Number(i.count) / total.value) * 100), mid: angle + sweep / 2 };

      angle += sweep;

      return slice;
    });
});

const active = ref(null);
const tip = ref(null);
const box = ref(null);

function show(slice, event) {
  active.value = slice.key;

  const rect = box.value?.getBoundingClientRect();

  if (event?.clientX && rect) {
    tip.value = { slice, x: event.clientX - rect.left, y: event.clientY - rect.top };
  } else {
    // keyboard focus: beside the slice's middle
    const [x, y] = point((OUTER + INNER) / 2, slice.mid);
    const scale = rect ? rect.width / SIZE : 1;

    tip.value = { slice, x: x * scale, y: y * scale };
  }
}

function hide() {
  active.value = null;
  tip.value = null;
}

function pick(slice) {
  if (slice.id) {
    emit('select', slice);
  }
}

/** A legend part's share of the whole, rounded as the slices are: "7%" or "7% of effort"; '—' for an empty whole. */
function shareText(item) {
  if (!total.value) {
    return '—';
  }

  const share = `${Math.round(((Number(item.count) || 0) / total.value) * 100)}%`;

  return props.shareSuffix ? `${share} ${props.shareSuffix}` : share;
}

function text(slice) {
  return `${slice.label}: ${props.format(slice.count)} (${slice.share}%)`;
}
</script>

<template>
  <div class="pie">
    <p v-if="!total" class="pl-caption">{{ emptyText }}</p>
    <template v-else>
      <div ref="box" class="ring" @mouseleave="hide">
        <svg :viewBox="`0 0 ${SIZE} ${SIZE}`" role="group" :aria-label="`${label}: ${slices.map(text).join(', ')}`">
          <path
            v-for="s in slices"
            :key="s.key"
            :d="s.d"
            class="slice"
            :class="[`s${s.slot % 8}`, { on: active === s.key, dim: active && active !== s.key, link: s.id, whole: slices.length === 1 }]"
            tabindex="0"
            role="img"
            :aria-label="text(s)"
            data-test="pie-slice"
            @mouseenter="show(s, $event)"
            @mousemove="show(s, $event)"
            @focus="show(s)"
            @blur="hide"
            @click="pick(s)"
            @keydown.enter.prevent="pick(s)"
          />
        </svg>
        <div class="centre" aria-hidden="true">
          <span class="total pl-mono">{{ format(total) }}</span>
          <span v-if="unit" class="pl-caption">{{ unit }}</span>
        </div>
        <div v-if="tip" class="tip" role="status" data-test="pie-tip" :style="{ left: `${tip.x}px`, top: `${tip.y}px` }">
          <span class="key" :class="`s${tip.slice.slot % 8}`" aria-hidden="true" />
          <b>{{ tip.slice.label }}</b>
          <span class="pl-mono">{{ format(tip.slice.count) }} · {{ tip.slice.share }}%</span>
        </div>
      </div>

      <ul class="legend" :aria-label="`${label}, as a list`">
        <li
          v-for="i in items"
          :key="i.key"
          :class="{ on: active === i.key, zero: !Number(i.count), 'with-share': shares }"
          @mouseenter="Number(i.count) && (active = i.key)"
          @mouseleave="active = null"
        >
          <span class="key" :class="`s${i.slot % 8}`" aria-hidden="true" />
          <span class="name">{{ i.label }}</span>
          <span class="pl-mono">{{ format(i.count) }}</span>
          <span v-if="shares" class="pl-mono pl-caption share" data-test="pie-share">{{ shareText(i) }}</span>
        </li>
      </ul>
    </template>
  </div>
</template>

<style scoped>
/* categorical slots 1-8: design tokens series-1..8, stepped per theme (tokens.css) */
.pie {
  display: grid;
  grid-template-columns: minmax(140px, 180px) minmax(0, 1fr);
  gap: var(--space-4);
  align-items: center;
}

.s0 { --c: var(--series-1); }
.s1 { --c: var(--series-2); }
.s2 { --c: var(--series-3); }
.s3 { --c: var(--series-4); }
.s4 { --c: var(--series-5); }
.s5 { --c: var(--series-6); }
.s6 { --c: var(--series-7); }
.s7 { --c: var(--series-8); }

.ring {
  position: relative;
}

svg {
  display: block;
  width: 100%;
  height: auto;
  overflow: visible;
}

.slice {
  fill: var(--c);
  /* a 2px surface gap between slices */
  stroke: var(--surface-raised);
  stroke-width: 2;
  transform-origin: 100px 100px;
  transition: transform 160ms ease, opacity 160ms ease;
  outline: none;
}

/* a single slice is the whole ring: no gap, or its two halves would show a seam */
.slice.whole {
  stroke: none;
}

.slice.link {
  cursor: pointer;
}

.slice.on {
  transform: scale(1.07);
}

.slice.dim {
  opacity: 0.55;
}

.slice:focus-visible {
  stroke: var(--focus);
  stroke-width: 3;
}

@media (prefers-reduced-motion: reduce) {
  .slice {
    transition: none;
  }
}

.centre {
  position: absolute;
  inset: 0;
  display: grid;
  place-content: center;
  text-align: center;
  pointer-events: none;
}

.total {
  font-size: 1.75rem;
  font-weight: 600;
  line-height: 1.1;
  color: var(--ink);
}

.tip {
  position: absolute;
  z-index: 2;
  transform: translate(12px, calc(-100% - 8px));
  display: grid;
  grid-template-columns: auto auto;
  gap: 2px var(--space-2);
  align-items: center;
  padding: var(--space-2) var(--space-3);
  border: 1px solid var(--border);
  border-radius: var(--radius-md);
  background: var(--surface-raised);
  box-shadow: var(--shadow-pop);
  color: var(--ink);
  font-size: 0.8125rem;
  white-space: nowrap;
  pointer-events: none;
}

.tip .pl-mono {
  grid-column: 2;
  color: var(--ink-muted);
}

.key {
  width: 10px;
  height: 10px;
  border-radius: 2px;
  background: var(--c);
  flex: none;
}

.legend {
  list-style: none;
  margin: 0;
  padding: 0;
  display: grid;
  gap: var(--space-2);
  min-width: 0;
}

.legend li {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr) auto;
  gap: var(--space-2);
  align-items: center;
  padding: 2px var(--space-1);
  border-radius: var(--radius-sm);
}

.legend li.with-share {
  grid-template-columns: auto minmax(0, 1fr) auto auto;
}

.legend .share {
  min-width: 3ch;
  text-align: right;
  white-space: nowrap;
}

.legend li.on {
  background: var(--surface-sunken);
}

.legend li.zero {
  color: var(--ink-muted);
}

.legend .name {
  overflow-wrap: anywhere;
}

@media (max-width: 520px) {
  .pie {
    grid-template-columns: minmax(0, 1fr);
    justify-items: center;
  }

  .ring {
    width: 180px;
  }

  .legend {
    width: 100%;
  }
}
</style>
