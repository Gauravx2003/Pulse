<template>
  <PlModal :open="open" title="Departments" size="lg" @close="emit('close')">
    <p class="pl-caption intro">
      The departments users can be in. Managers can only put users in their own department; renaming one moves its
      users with it, and a department someone is still in cannot be deleted.
    </p>

    <form class="add" novalidate @submit.prevent="add">
      <PlField
        v-model="newName"
        label="New department"
        autocomplete="off"
        :maxlength="120"
        :error="addError"
      />
      <button type="submit" class="pl-btn pl-btn-primary" :disabled="busy || !newName.trim()">Add department</button>
    </form>

    <PlAlert v-if="loadError" badge="Error" tone="danger">
      {{ loadError }}
      <template #action>
        <button type="button" class="pl-btn pl-btn-sm" @click="load">Retry</button>
      </template>
    </PlAlert>
    <p v-else-if="!loading && !items.length" class="pl-caption">No departments yet.</p>
    <ul v-else class="list" aria-label="Departments">
      <li v-for="d in items" :key="d.id" class="item">
        <template v-if="renaming === d.id">
          <form class="rename" novalidate @submit.prevent="rename(d)">
            <PlField v-model="renameValue" :label="`Rename ${d.name}`" autocomplete="off" :maxlength="120" :error="renameError" />
            <button type="submit" class="pl-btn pl-btn-sm pl-btn-primary" :disabled="busy || !renameValue.trim()">Save</button>
            <button type="button" class="pl-btn pl-btn-sm" @click="renaming = null">Cancel</button>
          </form>
        </template>
        <template v-else>
          <span class="name">{{ d.name }}</span>
          <span class="pl-caption count">{{ d.userCount }} user{{ d.userCount === 1 ? '' : 's' }}</span>
          <span class="acts">
            <button type="button" class="pl-btn pl-btn-sm" :aria-label="`Rename ${d.name}`" @click="startRename(d)">Rename</button>
            <button
              type="button"
              class="pl-btn pl-btn-sm pl-btn-danger"
              :aria-label="`Delete ${d.name}`"
              :disabled="busy || d.userCount > 0"
              :title="d.userCount > 0 ? 'Move its users to another department first.' : ''"
              @click="deleting = d"
            >Delete</button>
          </span>
        </template>
      </li>
    </ul>

    <template #actions>
      <button type="button" class="pl-btn" @click="emit('close')">Done</button>
    </template>
  </PlModal>

  <PlConfirm
    :open="Boolean(deleting)"
    :title="`Delete ${deleting?.name ?? 'department'}?`"
    message="Nobody is in this department. It leaves the list users can be put in."
    confirm-label="Delete department"
    :busy="busy"
    @cancel="deleting = null"
    @confirm="remove"
  />
</template>

<script setup>
// The Admin's department list (GET/POST/PUT/DELETE /users/departments, users.all): add, rename (its users move
// with it) and delete a department nobody is in. Emits `changed` after each change, so the Users screen reloads
// its form options and directory.
import { ref, watch } from 'vue';
import { ApiError, api } from '@/api/client.js';
import { PlAlert, PlConfirm, PlField, PlModal, showToast } from '@/ui/index.js';

const props = defineProps({
  open: { type: Boolean, default: false },
});

const emit = defineEmits(['close', 'changed']);

const items = ref([]);
const loading = ref(false);
const loadError = ref('');
const busy = ref(false);

const newName = ref('');
const addError = ref('');

const renaming = ref(null);
const renameValue = ref('');
const renameError = ref('');

const deleting = ref(null);

watch(
  () => props.open,
  (open) => {
    if (open) {
      newName.value = '';
      addError.value = '';
      renaming.value = null;
      load();
    }
  },
  { immediate: true },
);

async function load() {
  loading.value = true;
  loadError.value = '';

  try {
    items.value = (await api.get('/users/departments')).items ?? [];
  } catch (e) {
    loadError.value = e.message;
  } finally {
    loading.value = false;
  }
}

function messageOf(e) {
  return e instanceof ApiError ? e.message : 'Something went wrong. Try again.';
}

async function add() {
  const name = newName.value.trim();

  if (!name) {
    return;
  }

  busy.value = true;
  addError.value = '';

  try {
    await api.post('/users/departments', { name }, { quiet: true });
    showToast(`Department added · ${name}`);
    newName.value = '';
    emit('changed');
    await load();
  } catch (e) {
    addError.value = messageOf(e);
  } finally {
    busy.value = false;
  }
}

function startRename(d) {
  renaming.value = d.id;
  renameValue.value = d.name;
  renameError.value = '';
}

async function rename(d) {
  const name = renameValue.value.trim();

  busy.value = true;
  renameError.value = '';

  try {
    await api.put(`/users/departments/${d.id}`, { name, version: d.version }, { quiet: true });
    showToast(d.userCount ? `Renamed to ${name} · ${d.userCount} user${d.userCount === 1 ? '' : 's'} moved` : `Renamed to ${name}`);
    renaming.value = null;
    emit('changed');
    await load();
  } catch (e) {
    renameError.value = messageOf(e);
  } finally {
    busy.value = false;
  }
}

async function remove() {
  const d = deleting.value;

  busy.value = true;

  try {
    await api.delete(`/users/departments/${d.id}`);
    showToast(`Department deleted · ${d.name}`);
    deleting.value = null;
    emit('changed');
    await load();
  } catch {
    // the API client showed the error; the confirmation stays open
  } finally {
    busy.value = false;
  }
}
</script>

<style scoped>
.intro {
  margin: 0 0 var(--space-3);
}

.add,
.rename {
  display: flex;
  align-items: flex-end;
  gap: var(--space-2);
  flex-wrap: wrap;
}

.add {
  margin-bottom: var(--space-3);
}

.add :deep(.pl-field),
.rename :deep(.pl-field) {
  flex: 1 1 220px;
  margin: 0;
}

.list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.item {
  display: flex;
  align-items: center;
  gap: var(--space-3);
  min-height: 40px;
  padding: var(--space-1) 0;
  border-bottom: 1px solid var(--border);
}

.item:last-child {
  border-bottom: 0;
}

.item > .rename {
  flex: 1;
}

.name {
  flex: 1;
  min-width: 0;
  overflow-wrap: anywhere;
}

.count {
  white-space: nowrap;
}

.acts {
  display: inline-flex;
  gap: var(--space-1);
}

@media (max-width: 640px) {
  .item {
    flex-wrap: wrap;
  }

  .name {
    flex-basis: 100%;
  }
}
</style>
