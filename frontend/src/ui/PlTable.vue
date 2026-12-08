<template>
  <PlLoading v-if="loading" />
  <PlEmpty v-else-if="!rows.length" :text="emptyText">
    <slot name="empty" />
  </PlEmpty>
  <div v-else class="pl-tbl-wrap" role="region" :aria-label="label" tabindex="0">
    <table class="pl-table">
      <caption class="pl-sr-only">{{ label }}</caption>
      <thead>
        <tr>
          <th
            v-for="col in columns"
            :key="col.key"
            scope="col"
            :class="{ num: col.num }"
            :aria-sort="canSort(col) && sort.key === col.key ? (sort.desc ? 'descending' : 'ascending') : undefined"
          >
            <button v-if="canSort(col)" type="button" class="pl-sort" :class="{ 'is-active': sort.key === col.key }" @click="sortBy(col)">
              {{ col.label }}<span class="pl-sort-arrow" aria-hidden="true">{{ arrow(col) }}</span>
            </button>
            <template v-else>{{ col.label }}</template>
          </th>
        </tr>
      </thead>
      <tbody>
        <tr
          v-for="(row, i) in shownRows"
          :key="rowKey ? row[rowKey] : i"
          :class="{ 'is-clickable': clickable, 'is-flagged': flagged?.(row) }"
          :tabindex="clickable ? 0 : undefined"
          @click="open(row)"
          @keydown="onKey($event, row)"
        >
          <td v-for="col in columns" :key="col.key" :class="{ num: col.num }">
            <slot :name="`cell-${col.key}`" :row="row" :value="row[col.key]">{{ display(row[col.key]) }}</slot>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>

<script setup>
// Scrolling table (reference section 3, "Table"): scrolls inside its own container so the page never
// scrolls sideways; numbers right-aligned in mono; clickable rows open on click or Enter. A missing
// value shows "—", never null or undefined. With `sortable`, a click on a header sorts by that column (numbers
// largest first, text A to Z; a second click reverses); missing values always go last. Numbers are read from shown
// text too ("3.5 h"), so rows need no extra fields; a column whose shown text does not sort well names the row field to
// sort by (`sortBy`), and a column that cannot be sorted says `sortable: false`. Numbers go before text in one column.
import { computed, reactive } from 'vue';
import PlEmpty from './PlEmpty.vue';
import PlLoading from './PlLoading.vue';

const props = defineProps({
  /** [{ key, label, num?, sortBy?, sortable? }] */
  columns: { type: Array, required: true },
  rows: { type: Array, default: () => [] },
  /** Accessible name of the table and its scroll region. */
  label: { type: String, required: true },
  rowKey: { type: String, default: '' },
  clickable: { type: Boolean, default: false },
  flagged: { type: Function, default: null },
  loading: { type: Boolean, default: false },
  emptyText: { type: String, default: 'No rows to show.' },
  /** Headers sort the rows on click. */
  sortable: { type: Boolean, default: false },
});

const emit = defineEmits(['row-click']);

function open(row) {
  if (props.clickable) {
    emit('row-click', row);
  }
}

function onKey(event, row) {
  if (event.key === 'Enter' && event.target === event.currentTarget) {
    event.preventDefault();
    open(row);
  }
}

const sort = reactive({ key: '', desc: false });

function canSort(col) {
  return props.sortable && col.sortable !== false;
}

function sortBy(col) {
  if (sort.key === col.key) {
    sort.desc = !sort.desc;
  } else {
    sort.key = col.key;
    sort.desc = !!col.num;
  }
}

function arrow(col) {
  if (sort.key !== col.key) {
    return '';
  }

  return sort.desc ? ' ↓' : ' ↑';
}

/** A cell as a sort key: a number when it reads as one ("12", "3.5 h", "40%"), else lower-case text, else null. */
function sortValue(value) {
  if (value === null || value === undefined || value === '' || value === '—') {
    return null;
  }

  if (typeof value === 'number') {
    return Number.isFinite(value) ? value : null;
  }

  const text = String(value).trim();
  const n = /^-?\d+(\.\d+)?/.exec(text.replace(/,/g, ''));

  return n ? Number(n[0]) : text.toLowerCase();
}

const shownRows = computed(() => {
  if (!props.sortable || !sort.key) {
    return props.rows;
  }

  const sign = sort.desc ? -1 : 1;
  const field = props.columns.find((c) => c.key === sort.key)?.sortBy || sort.key;

  return [...props.rows].sort((a, b) => {
    const x = sortValue(a[field]);
    const y = sortValue(b[field]);

    if (x === null || y === null) {
      return x === y ? 0 : x === null ? 1 : -1;
    }

    if (typeof x === 'number' && typeof y === 'number') {
      return sign * (x - y);
    }

    if (typeof x !== typeof y) {
      return typeof x === 'number' ? -1 : 1;
    }

    return sign * String(x).localeCompare(String(y));
  });
});

function display(value) {
  if (value === null || value === undefined || value === '' || (typeof value === 'number' && !Number.isFinite(value))) {
    return '—';
  }

  return value;
}
</script>

<style scoped>
.pl-sort {
  all: unset;
  cursor: pointer;
  font: inherit;
  letter-spacing: inherit;
  text-transform: inherit;
  color: inherit;
  white-space: nowrap;
}

.pl-sort:hover,
.pl-sort.is-active {
  color: var(--ink);
}

.pl-sort:focus-visible {
  outline: 2px solid var(--focus, var(--brand));
  outline-offset: 2px;
  border-radius: var(--radius-sm);
}
</style>
