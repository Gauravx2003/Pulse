<template>
  <main class="pl pl-signin">
    <div class="pl-card pl-signin-card">
      <div class="logo"><i aria-hidden="true"></i>Pulse</div>
      <div>
        <h1>{{ reset ? 'Choose a new password' : 'Set your password' }}</h1>
        <p class="pl-muted">
          {{ reset ? 'Then you are signed in with it.' : 'Welcome to Pulse. Choose the password you will sign in with.' }}
        </p>
      </div>

      <PlAlert v-if="!token" badge="Link" tone="danger">
        This link has no token. Open the whole link you were sent, or ask your manager or HR for a new invite.
      </PlAlert>
      <template v-else>
        <PlAlert v-if="signedInAs" badge="Signed in">
          You are signed in as {{ signedInAs }}. Setting this password signs you in as the invited user instead. To stay
          signed in, open the link in a private window or another browser.
        </PlAlert>
        <form class="pl-form" novalidate @submit.prevent="submit">
          <PlField
            v-model="password"
            label="New password"
            type="password"
            autocomplete="new-password"
            :maxlength="200"
            hint="At least 8 characters, not your email or name."
            :error="errors.password"
          />
          <PlField
            v-model="again"
            label="Confirm password"
            type="password"
            autocomplete="new-password"
            :maxlength="200"
            :error="errors.again"
          />
          <PlFormError :message="error" />
          <button type="submit" class="pl-btn pl-btn-primary" :disabled="busy">
            {{ reset ? 'Save and sign in' : 'Set password and sign in' }}
          </button>
        </form>
      </template>
      <p class="pl-caption"><RouterLink to="/sign-in">Back to sign-in</RouterLink></p>
    </div>
  </main>
</template>

<script setup>
// The page an invite or reset link opens (/set-password#token=…, /reset-password#token=…). The token is in the
// fragment, so it never reaches a server log; it is read once and dropped from the address bar. The server checks
// the link (once, not expired) and the password policy and answers with a session, as sign-in does.
import { computed, reactive, ref } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { PlAlert, PlField, PlFormError, showToast } from '../ui/index.js';
import { session, setPassword } from './session.js';

const route = useRoute();
const router = useRouter();

const reset = computed(() => route.name === 'reset-password');

function readToken() {
  const hash = typeof window !== 'undefined' ? window.location.hash : route.hash;
  const value = new URLSearchParams((hash ?? '').replace(/^#/, '')).get('token');

  if (value && typeof window !== 'undefined') {
    window.history.replaceState(window.history.state, '', window.location.pathname);
  }

  return value;
}

const token = readToken();

const signedInAs = computed(() => (session.status === 'signed-in' ? session.me?.user?.name ?? '' : ''));

const password = ref('');
const again = ref('');
const errors = reactive({});
const error = ref('');
const busy = ref(false);

function validate() {
  Object.keys(errors).forEach((k) => delete errors[k]);

  if (!password.value) {
    errors.password = 'Enter a new password.';
  } else if (password.value.length < 8) {
    errors.password = 'Password needs at least 8 characters.';
  }

  if (password.value && again.value !== password.value) {
    errors.again = 'The passwords do not match.';
  }

  return Object.keys(errors).length === 0;
}

async function submit() {
  if (busy.value || !validate()) {
    return;
  }

  error.value = '';
  busy.value = true;

  try {
    const me = await setPassword(token, password.value);

    password.value = '';
    again.value = '';
    showToast(`Password set · signed in as ${me.user.name}`);
    await router.replace(me.landing ?? '/');
  } catch (e) {
    error.value = e.message || 'The password could not be set. Try again.';
  } finally {
    busy.value = false;
  }
}
</script>
