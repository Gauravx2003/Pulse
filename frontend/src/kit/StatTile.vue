<template>
  <component
    :is="action ? 'button' : 'div'"
    :type="action ? 'button' : undefined"
    class="pl-stat"
    :class="{ 'is-action': action, 'is-active': active }"
    :aria-pressed="action && pressable ? String(active) : undefined"
    @click="action && emit('select')"
  >
    <span class="pl-eyebrow">{{ eyebrow }}</span>
    <span class="pl-stat-value">{{ value }}<small v-if="unit">{{ unit }}</small></span>
    <span class="pl-stat-foot">
      <Badge v-if="badge" :text="badge" :tone="badgeTone" />
      <slot name="foot">{{ foot }}</slot>
    </span>
    <span v-if="action" class="cue">{{ action }} <span aria-hidden="true">→</span></span>
  </component>
</template>

<script setup>
import Badge from './Badge.vue';

/**
 * StatTile (reference/3-design-system/components/StatTile): one headline number, already rounded,
 * with its unit and a footnote that names what it is compared against. The band goes in the badge
 * as a word; the number itself is never colored. With `action` the tile is a button that names what
 * a click does ("View list") and emits `select`; `pressable` makes it a toggle whose state is `active`.
 */
defineProps({
  eyebrow: { type: String, required: true },
  value: { type: [String, Number], required: true },
  unit: { type: String, default: '' },
  foot: { type: String, default: '' },
  badge: { type: String, default: '' },
  badgeTone: { type: String, default: '' },
  action: { type: String, default: '' },
  pressable: { type: Boolean, default: false },
  active: { type: Boolean, default: false },
});

const emit = defineEmits(['select']);
</script>

<style scoped>
.is-action {
  width: 100%;
  font: inherit;
  color: inherit;
  text-align: left;
  cursor: pointer;
  transition: border-color 120ms ease, background-color 120ms ease;
}

.is-action:hover {
  border-color: var(--border-strong);
}

.is-action:focus-visible {
  outline: 2px solid var(--focus);
  outline-offset: 2px;
}

.is-active {
  border-color: var(--brand);
}

.cue {
  margin-top: auto;
  padding-top: var(--space-1);
  font-size: 12px;
  line-height: 16px;
  color: var(--ink-muted);
}

.is-action:hover .cue,
.is-active .cue {
  color: var(--brand-ink);
}
</style>
