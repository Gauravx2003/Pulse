<template>
  <PlModal :open="open" :title="tool?.tile?.name ?? 'Settings'" size="lg" @close="emit('close')">
    <PlTabs v-model="tab" :tabs="TABS" label="Settings sections" :panel-id="panelId" />
    <div :id="panelId" role="tabpanel" class="settings-panel">
      <template v-if="tab === 'credentials' && live">
        <dl class="facts">
          <template v-for="f in liveFacts" :key="f.name">
            <dt>{{ f.label }}</dt>
            <dd :class="{ 'pl-mono': f.mono }">{{ f.value }}</dd>
          </template>
          <dt>{{ connection?.secretSpec?.label ?? 'Secret' }}</dt>
          <dd class="pl-mono">{{ stored?.hasSecret ? `••••${stored.last4 ?? ''}` : 'Not stored (disconnected)' }}</dd>
          <dt>Expires</dt>
          <dd>{{ stored?.expiresAt ? formatDateWithYear(stored.expiresAt) : 'No expiry known' }}</dd>
          <dt>Saved</dt>
          <dd>{{ stored?.rotatedAt ? formatDateTime(stored.rotatedAt) : '—' }}</dd>
        </dl>
        <p class="pl-caption">The secret is stored encrypted and shown as the last 4 characters only.</p>
      </template>

      <template v-else-if="tab === 'credentials'">
        <dl class="facts">
          <dt>Method</dt>
          <dd>{{ tool?.method ?? 'Not set' }}</dd>
          <template v-for="(value, key) in tool?.credentials ?? {}" :key="key">
            <dt>{{ labelOf(key) }}</dt>
            <dd class="pl-mono">{{ value }}</dd>
          </template>
          <dt>Saved</dt>
          <dd>{{ tool?.savedAt ? `${formatDateWithYear(tool.savedAt)} · ${tool.savedBy ?? '—'}` : '—' }}</dd>
          <dt>Rotation</dt>
          <dd>{{ tool?.rotateDays ? `Every ${tool.rotateDays} days` : '—' }}</dd>
          <dt>Last test</dt>
          <dd>
            <template v-if="tool?.testedAt">
              {{ formatDateTime(tool.testedAt) }} ·
              <Badge :text="tool.testOk ? 'Passed' : 'Failed'" :tone="tool.testOk ? 'ok' : 'danger'" />
            </template>
            <template v-else>Never</template>
          </dd>
        </dl>
        <p class="pl-caption">Secrets are shown as the last 4 characters only.</p>
      </template>

      <template v-else-if="tab === 'scopes'">
        <dl class="facts">
          <dt>Reads</dt>
          <dd>{{ tool?.tile?.reads }}</dd>
          <dt>Feeds</dt>
          <dd>{{ tool?.tile?.feeds }}</dd>
          <dt>Pulse needs</dt>
          <dd class="pl-mono">{{ (live ? connection?.requiredScopes : tool?.scopes)?.join(', ') || '—' }}</dd>
          <template v-if="!live">
            <dt>Reported{{ tool?.reportedScopesSimulated ? ' (simulated)' : '' }}</dt>
            <dd class="pl-mono">{{ (tool?.reportedScopes ?? []).join(', ') || '—' }}</dd>
          </template>
        </dl>
        <p v-if="live" class="pl-caption">Run Test connection to see the scopes the tool reports for the stored credentials.</p>
        <PlAlert v-if="!live && tool?.scopeWarning" badge="Scope">{{ tool.scopeWarning }}</PlAlert>
      </template>

      <template v-else>
        <PlField
          v-model="syncMode"
          label="Sync mode"
          type="select"
          required
          :options="(tool?.syncModes ?? []).map((m) => ({ value: m, label: SYNC_MODE_LABELS[m] ?? m }))"
          :hint="syncHelp"
        />
        <button type="button" class="pl-btn pl-btn-sm save-sync" :disabled="busy || syncMode === tool?.syncMode" @click="saveSync">
          Save sync mode
        </button>
        <section v-if="showWebhook" class="webhook" aria-labelledby="webhook-heading">
          <h3 id="webhook-heading" class="pl-field-label">Webhook</h3>
          <template v-if="generated">
            <p class="pl-caption">
              Copy this URL now and register it in {{ tool?.tile?.name }}. It is shown only once; afterwards only its last 4
              characters are.
            </p>
            <div class="webhook-url">
              <code class="pl-mono" data-test="webhook-url">{{ generated.url }}</code>
              <button type="button" class="pl-btn pl-btn-sm" @click="copyUrl">Copy URL</button>
            </div>
          </template>
          <dl v-else class="facts">
            <dt>URL</dt>
            <dd class="pl-mono" data-test="webhook-masked">{{ webhook.configured ? `••••${webhook.last4 ?? ''}` : 'Not generated yet' }}</dd>
          </dl>
          <p class="pl-caption" data-test="webhook-last-event">{{ lastEvent }}</p>
          <p class="pl-note">
            {{ registerNote }} Full steps: <span class="pl-mono">{{ WEBHOOK_RUNBOOK }}</span>.
          </p>
          <button
            type="button"
            class="pl-btn pl-btn-sm webhook-generate"
            :disabled="busy"
            @click="webhook.configured || generated ? (confirmRegenerate = true) : generate()"
          >
            {{ webhook.configured || generated ? 'Regenerate secret' : 'Generate webhook URL' }}
          </button>
        </section>
        <PlTable :columns="SYNC_COLUMNS" :rows="syncRows" label="Recent syncs" empty-text="No syncs yet." />
      </template>
    </div>
    <template #actions>
      <button
        type="button"
        class="pl-btn pl-btn-danger"
        :disabled="busy || (live && !stored?.hasSecret)"
        @click="confirmDisconnect = true"
      >
        Disconnect
      </button>
      <button type="button" class="pl-btn" @click="emit('change-credentials')">Test connection</button>
      <button type="button" class="pl-btn" @click="emit('change-credentials')">Change credentials</button>
      <button type="button" class="pl-btn pl-btn-primary" @click="emit('close')">Close</button>
    </template>
  </PlModal>

  <PlConfirm
    :open="confirmRegenerate"
    title="Regenerate the webhook secret?"
    :message="`The current webhook URL stops working at once. Register the new URL in ${tool?.tile?.name ?? 'the tool'} to keep near-real-time syncs; the hourly poll covers the gap.`"
    confirm-label="Regenerate"
    :busy="busy"
    @cancel="confirmRegenerate = false"
    @confirm="generate"
  />

  <PlConfirm
    :open="confirmDisconnect"
    :title="`Disconnect ${tool?.tile?.name ?? ''}?`"
    :message="
      live
        ? 'Pulse deletes the stored secret and stops syncing this tool. Every row already synced stays.'
        : 'Pulse stops reading from this tool and removes the stored credentials. Data already synced stays.'
    "
    confirm-label="Disconnect"
    :busy="busy"
    @cancel="confirmDisconnect = false"
    @confirm="disconnect"
  />
</template>

<script setup>
// Settings modal (reference 11.3 "Settings modal (<tool>)"): tabs Credentials · Data & scopes · Sync;
// actions Change credentials · Test connection · Disconnect · Close. Stored secrets are masked by the
// server; testing needs the secret again, so Test connection opens the credentials form. For a live
// connector (task 24.7) the Credentials tab shows the stored config by its schema labels, the secret's
// last 4 and the expiry, and Disconnect deletes the secret through the generic live route.
import { computed, ref, watch } from 'vue';
import { api } from '@/api/client.js';
import { Badge } from '@/kit/index.js';
import { uid } from '@/ui/dialog.js';
import { formatDateTime, formatDateWithYear } from '@/ui/format.js';
import { PlAlert, PlConfirm, PlField, PlModal, PlTable, PlTabs, showToast } from '@/ui/index.js';
import { can } from '@/shell/session.js';
import { SYNC_MODE_LABELS, WEBHOOK_RUNBOOK, lastEventText, syncModeHelp, webhookRegisterNote } from './presentation.js';

const TABS = [
  { key: 'credentials', label: 'Credentials' },
  { key: 'scopes', label: 'Data & scopes' },
  { key: 'sync', label: 'Sync' },
];

const SYNC_COLUMNS = [
  { key: 'when', label: 'When' },
  { key: 'message', label: 'Result' },
  { key: 'outcome', label: 'Outcome' },
];

const props = defineProps({
  open: { type: Boolean, default: false },
  tool: { type: Object, default: null },
  /** GET /integrations/:tool/connection for a live connector, else null */
  connection: { type: Object, default: null },
});

const emit = defineEmits(['close', 'change-credentials', 'changed']);

const panelId = uid('settings');
const tab = ref('credentials');
const syncMode = ref('');
const busy = ref(false);
const confirmDisconnect = ref(false);
const confirmRegenerate = ref(false);
/** {url, last4} right after Generate; the only time the full URL is on screen (cleared on close). */
const generated = ref(null);

watch(
  () => [props.open, props.tool],
  () => {
    if (props.open) {
      syncMode.value = props.tool?.syncMode ?? '';
    }
  },
  { immediate: true },
);

watch(
  () => props.open,
  () => {
    tab.value = 'credentials';
    generated.value = null;
    confirmRegenerate.value = false;
  },
);

// the webhook panel (change jira-scheduled-sync-and-webhooks 6.1): tools whose connector accepts webhooks,
// for Admins only; the full URL is shown once, right after Generate, then only its last 4 characters
const webhook = computed(() => props.tool?.webhook ?? { supported: false, configured: false });
const showWebhook = computed(() => Boolean(webhook.value.supported) && can('integrations.manage'));
const lastEvent = computed(() => lastEventText(webhook.value.lastEventAt));
const registerNote = computed(() => webhookRegisterNote(props.tool?.tile?.id, props.tool?.tile?.name));

// live once a live connection was saved; until then a live-capable tool keeps its Phase 1 settings
const live = computed(() => Boolean(props.connection?.connection));
const stored = computed(() => props.connection?.connection ?? null);

/** What the selected sync mode does for this tool: automatic syncs for a live tool, stored only for a seeded one. */
const syncHelp = computed(() =>
  syncModeHelp(syncMode.value, { liveConnector: Boolean(props.tool?.tile?.liveConnector), live: live.value }),
);

/** Stored config values labelled by the connector's own schema. */
const liveFacts = computed(() =>
  (props.connection?.configSchema?.fields ?? [])
    .filter((f) => stored.value?.config?.[f.name] != null)
    .map((f) => {
      const v = stored.value.config[f.name];
      const option = (f.options ?? []).find((o) => (typeof o === 'object' ? o.value : o) === v);

      return {
        name: f.name,
        label: f.label ?? f.name,
        value: Array.isArray(v) ? v.join(', ') : typeof v === 'boolean' ? (v ? 'Yes' : 'No') : (option?.label ?? String(v)),
        mono: f.type === 'url' || f.type === 'list' || f.type === 'text',
      };
    }),
);

const syncRows = computed(() =>
  (props.tool?.syncLog?.items ?? props.tool?.syncLog ?? []).map((s) => ({
    id: s.id,
    when: formatDateTime(s.started_at),
    message: s.message,
    outcome: s.outcome === 'success' ? 'OK' : s.outcome === 'running' ? 'Running' : 'Error',
  })),
);

function labelOf(key) {
  for (const m of props.tool?.methods ?? []) {
    const f = m.fields.find((x) => x.key === key);

    if (f) {
      return f.label;
    }
  }

  return key;
}

async function saveSync() {
  busy.value = true;

  try {
    await api.put(`/integrations/tools/${props.tool.tile.id}/settings`, { syncMode: syncMode.value });
    showToast(`Sync mode saved · ${SYNC_MODE_LABELS[syncMode.value] ?? syncMode.value}`);
    emit('changed');
  } catch {
    // shown by the API client
  } finally {
    busy.value = false;
  }
}

async function generate() {
  busy.value = true;

  try {
    generated.value = await api.post(`/integrations/${encodeURIComponent(props.tool.tile.id)}/webhook-secret`, {});
    confirmRegenerate.value = false;
    showToast(`Webhook URL generated · ${props.tool.tile.name}`);
    emit('changed');
  } catch {
    // shown by the API client
  } finally {
    busy.value = false;
  }
}

async function copyUrl() {
  try {
    await navigator.clipboard.writeText(generated.value.url);
    showToast('Webhook URL copied');
  } catch {
    showToast('Copy is blocked here — select the URL and copy it');
  }
}

async function disconnect() {
  busy.value = true;

  try {
    const id = encodeURIComponent(props.tool.tile.id);

    await api.delete(live.value ? `/integrations/${id}/connection` : `/integrations/tools/${id}/credentials`);
    showToast(`Disconnected · ${props.tool.tile.name}`);
    confirmDisconnect.value = false;
    emit('changed');
    emit('close');
  } catch {
    // shown by the API client
  } finally {
    busy.value = false;
  }
}
</script>

<style scoped>
.settings-panel {
  display: flex;
  flex-direction: column;
  gap: var(--space-3);
}

.facts {
  display: grid;
  grid-template-columns: minmax(120px, max-content) minmax(0, 1fr);
  gap: var(--space-2) var(--space-4);
  margin: 0;
}

.facts dt {
  color: var(--ink-muted);
  font-size: 13px;
}

.facts dd {
  margin: 0;
  overflow-wrap: anywhere;
}

.save-sync,
.webhook-generate {
  align-self: flex-start;
}

.webhook {
  display: flex;
  flex-direction: column;
  gap: var(--space-2);
  border-top: 1px solid var(--border);
  padding-top: var(--space-3);
}

.webhook h3 {
  margin: 0;
}

.webhook p {
  margin: 0;
}

.webhook-url {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: var(--space-2);
}

.webhook-url code {
  overflow-wrap: anywhere;
  min-width: 0;
  flex: 1 1 240px;
}
</style>
