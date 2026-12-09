<template>
  <div v-if="options.length > 1" ref="root" class="pl-person-pick">
    <input
      ref="input"
      v-model="query"
      type="text"
      class="pl-input is-sm"
      role="combobox"
      aria-label="Person"
      aria-autocomplete="list"
      aria-controls="pl-person-list"
      :aria-expanded="open"
      :aria-activedescendant="open && matches[active] ? optionId(matches[active]) : undefined"
      autocomplete="off"
      spellcheck="false"
      placeholder="Search people"
      @focus="openList"
      @click="openList"
      @input="onInput"
      @keydown="onKey"
      @blur="onBlur"
    />
    <ul v-if="open" id="pl-person-list" class="pl-person-list" role="listbox" aria-label="People">
      <li
        v-for="(p, i) in matches"
        :id="optionId(p)"
        :key="p.id"
        role="option"
        :aria-selected="p.id === currentId"
        :class="{ 'is-active': i === active }"
        @mousedown.prevent="choose(p)"
        @mousemove="active = i"
      >
        {{ label(p) }}
      </li>
      <li v-if="!matches.length" class="is-empty" aria-disabled="true">No one matches “{{ query }}”</li>
    </ul>
  </div>
</template>

<script setup>
// Person selector on person pages for managers and Admin (reference section 3); the list is the
// server-side policy scope from GET /people, never filtered by policy in the browser. Typing narrows
// the list by name (a combobox), Enter or a click picks, Esc puts the chosen name back.
import { computed, onMounted, ref, watch } from 'vue';
import { loadPeople, people, personState, setPerson } from './person.js';
import { session } from './session.js';

const selfId = computed(() => session.me?.user?.personId ?? null);

const options = computed(() => people.value ?? []);

const currentId = computed(() => personState.id ?? selfId.value ?? null);
const current = computed(() => options.value.find((p) => p.id === currentId.value) ?? null);

const root = ref(null);
const input = ref(null);
const open = ref(false);
const query = ref('');
const filtering = ref(false);
const active = ref(0);

function label(p) {
  return `${p.name}${p.id === selfId.value ? ' (me)' : ''}`;
}

function optionId(p) {
  return `pl-person-opt-${p.id}`;
}

const matches = computed(() => {
  const q = filtering.value ? query.value.trim().toLowerCase() : '';

  return q ? options.value.filter((p) => p.name.toLowerCase().includes(q)) : options.value;
});

function showCurrent() {
  query.value = current.value ? current.value.name : '';
  filtering.value = false;
}

watch(current, showCurrent, { immediate: true });

function openList() {
  if (open.value) {
    return;
  }

  open.value = true;
  filtering.value = false;
  active.value = Math.max(0, matches.value.findIndex((p) => p.id === currentId.value));
  input.value?.select();
  scrollActive();
}

function onInput() {
  filtering.value = true;
  open.value = true;
  active.value = 0;
}

function choose(p) {
  setPerson(p.id === selfId.value ? null : p.id);
  close();
  input.value?.blur();
}

function close() {
  open.value = false;
  showCurrent();
}

function onBlur() {
  close();
}

function scrollActive() {
  requestAnimationFrame(() => {
    const el = root.value?.querySelector('.pl-person-list .is-active');
    el?.scrollIntoView?.({ block: 'nearest' });
  });
}

function onKey(e) {
  const n = matches.value.length;

  if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
    e.preventDefault();

    if (!open.value) {
      openList();
      return;
    }

    if (n) {
      active.value = (active.value + (e.key === 'ArrowDown' ? 1 : -1) + n) % n;
      scrollActive();
    }
  } else if (e.key === 'Enter') {
    if (open.value && matches.value[active.value]) {
      e.preventDefault();
      choose(matches.value[active.value]);
    }
  } else if (e.key === 'Escape') {
    if (open.value) {
      e.preventDefault();
      close();
      input.value?.select();
    }
  } else if (e.key === 'Tab') {
    close();
  }
}

onMounted(() => {
  loadPeople().catch((e) => console.error('GET /people failed', e));
});
</script>
