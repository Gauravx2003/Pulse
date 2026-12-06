/**
 * Presentation of the Users screens: badge tones, the built-in role descriptions shown in the KPI row,
 * and initials (reference 11.1). No rule lives here; departments come from the server's list.
 */
export const ROLE_TONES = { Admin: 'danger', Manager: 'brand' };

export const STATUS_TONES = { Active: 'ok', Invited: 'accent' };

/** The built-in roles in KPI order with the prototype's descriptions. */
export const BUILT_IN_ROLES = [
  { name: 'Admin', key: 'admins', description: 'HR / system admin — everything' },
  { name: 'Manager', key: 'managers', description: 'People manager — own team' },
  { name: 'Employee', key: 'employees', description: 'Individual contributor — own data only' },
];

export function initials(name) {
  return String(name ?? '')
    .split(/\s+/)
    .filter(Boolean)
    .map((w) => w[0])
    .join('')
    .slice(0, 2)
    .toUpperCase();
}

/** E-mail alias states (change tfs-live-connector 8.3): a proposal waits for HR; only an approved alias counts. */
export const ALIAS_STATUS = {
  proposed: { text: 'Pending', tone: 'accent' },
  approved: { text: 'Approved', tone: 'ok' },
  rejected: { text: 'Rejected', tone: 'danger' },
};

export function aliasStatus(status) {
  return ALIAS_STATUS[status] ?? { text: String(status ?? '—'), tone: '' };
}

/** A loose client check before sending; the server decides (it also refuses the person's work e-mail). */
export function looksLikeEmail(text) {
  return /^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(String(text ?? '').trim());
}
