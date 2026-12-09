import { onBeforeUnmount, reactive, ref, watchEffect } from 'vue';
import { api } from '../api/client.js';
import { onViewReset, readView, writeView } from './viewState.js';

/**
 * The person shown on person pages (reference section 3: "a person selector on person pages
 * (managers and Admin)"). Null means the signed-in user themself. Reset at sign-in.
 */
const KEY = 'person';

export const personState = reactive({ id: readView(KEY) });

onViewReset(() => {
  personState.id = null;
  people.value = null;
  loading = null;
});

export function setPerson(id) {
  personState.id = id || null;
  writeView(KEY, personState.id);
}

/** GET /people: the people the user may open, from the server-side policy scope. */
export const people = ref(null);
let loading = null;

export function loadPeople() {
  if (!loading) {
    loading = api
      .get('/people')
      .then((rows) => {
        people.value = rows;
        return rows;
      })
      .catch((e) => {
        loading = null;
        throw e;
      });
  }

  return loading;
}

/**
 * Whether the screen on show lets the top-bar person selector appear. A screen with a Team tab, or
 * a tab that is not about one person (Build health, My accounts), hides it there: the selector shows
 * only where picking a person changes what is on screen. The owner token keeps a screen that is
 * leaving from clearing the flag of the one that replaced it.
 */
export const personSelectorHidden = ref(false);
let selectorOwner = null;

/** Call in a screen's setup: the selector shows only while visible() is true. */
export function usePersonSelectorWhen(visible) {
  const owner = {};

  watchEffect(() => {
    selectorOwner = owner;
    personSelectorHidden.value = !visible();
  });

  onBeforeUnmount(() => {
    if (selectorOwner === owner) {
      selectorOwner = null;
      personSelectorHidden.value = false;
    }
  });
}
