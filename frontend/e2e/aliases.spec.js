import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Change tfs-live-connector 8.3: the e-mail alias screens against the real backend. Arjun proposes aliases on
 * My profile; HR (Anita, users.all) approves one, rejects one with a reason, adds and removes an alias in Users →
 * Edit user, and is refused an address that belongs to someone else. A Manager (users.team) gets no alias panel.
 * Addresses are invented (example.test) and removed again after the run.
 */

const unique = `${Date.now().toString(36)}${Math.floor(Math.random() * 1e4)}`;
const KEEP = `e2e.alias.keep.${unique}@example.test`;
const DROP = `e2e.alias.drop.${unique}@example.test`;
const ADDED = `e2e.alias.added.${unique}@example.test`;

const toast = (page, text) => page.locator('.pl-toast').filter({ hasText: text });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });

test.describe.configure({ mode: 'serial' });

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

// The proposer is Arjun, not Priya: the decisions notify the proposer, and the Notifications suite counts Priya's
// unread items while this file may be running beside it.
const PROPOSER = { email: 'arjun@pulse.demo', name: 'Arjun Mehta' };

test.afterAll(() => {
  sql(`DELETE FROM person_email_aliases WHERE email LIKE 'e2e.alias.%${unique}@example.test'`);
  sql(`DELETE FROM notifications WHERE kind = 'alias' AND user_id = (SELECT id FROM users WHERE email = '${PROPOSER.email}')`);
});

/** Opens Users → Edit `name` as the signed-in user and returns the modal. */
async function editUser(page, name) {
  await page.goto('/users');
  await page.getByRole('button', { name: `Edit ${name}` }).click();

  return page.getByRole('dialog', { name: `Edit ${name}` });
}

test('Employee: My profile from the menu, proposes two aliases, a bad address is refused first', async ({ page }) => {
  await signIn(page, PROPOSER.email);
  await page.getByRole('navigation', { name: 'Main' }).getByRole('link', { name: 'My profile' }).click();

  await expect(page).toHaveURL(/\/profile$/);
  await expect(page.getByRole('heading', { level: 1, name: PROPOSER.name })).toBeVisible();
  await expect(page.locator('.pl-hdr .pl-caption')).toContainText(PROPOSER.email);
  await expect(page.getByRole('navigation', { name: 'Breadcrumb' })).toContainText('My profile');

  const aliases = card(page, 'E-mail aliases');

  await expect(aliases.getByRole('heading', { name: 'Propose an e-mail alias' })).toBeVisible();

  await aliases.getByLabel('E-mail address').fill('not an address');
  await aliases.getByRole('button', { name: 'Propose alias' }).click();
  await expect(aliases).toContainText('Enter one e-mail address.');

  for (const address of [KEEP, DROP]) {
    await aliases.getByLabel('E-mail address').fill(address);
    await aliases.getByLabel('Why (optional)').fill('My Git commit e-mail');
    await aliases.getByRole('button', { name: 'Propose alias' }).click();
    await expect(toast(page, `Proposal sent to HR · ${address}`)).toBeVisible();

    const item = aliases.getByRole('listitem').filter({ hasText: address });

    await expect(item).toContainText('Pending');
    await expect(item).toContainText('Waiting for HR');
  }

  await expectNoHorizontalScroll(page);
});

test('HR: approves one proposal, rejects the other with a reason, adds and removes an alias', async ({ page }) => {
  await signIn(page, DEMO.admin);

  const modal = await editUser(page, PROPOSER.name);
  const panel = modal.locator('[data-test="aliases-panel"]');
  const pending = panel.getByRole('list', { name: 'Pending alias proposals' });
  const approved = panel.getByRole('list', { name: 'Approved aliases' });

  await expect(panel.getByRole('heading', { name: 'E-mail aliases' })).toBeVisible();
  await expect(pending.getByRole('listitem').filter({ hasText: KEEP })).toContainText(`Proposed by ${PROPOSER.name}`);
  await expect(pending.getByRole('listitem').filter({ hasText: KEEP })).toContainText('My Git commit e-mail');

  await panel.getByRole('button', { name: `Approve ${KEEP}` }).click();
  await expect(toast(page, `Alias approved · ${KEEP}`)).toBeVisible();
  await expect(approved.getByRole('listitem').filter({ hasText: KEEP })).toContainText('approved by Anita Desai');

  await panel.getByRole('button', { name: `Reject ${DROP}` }).click();
  await panel.getByLabel(`Reason for rejecting ${DROP} (optional)`).fill('Shared team mailbox');
  await panel.getByRole('button', { name: 'Reject proposal' }).click();
  await expect(toast(page, `Proposal rejected · ${DROP}`)).toBeVisible();
  await expect(panel.getByRole('list', { name: 'Rejected alias proposals' }).getByRole('listitem').filter({ hasText: DROP })).toContainText(
    'Shared team mailbox',
  );
  await expect(panel.getByRole('list', { name: 'Pending alias proposals' }).getByRole('listitem').filter({ hasText: DROP })).toHaveCount(0);

  await panel.getByLabel('Add an alias').fill(ADDED);
  await panel.getByRole('button', { name: 'Add alias' }).click();
  await expect(toast(page, `Alias added · ${ADDED}`)).toBeVisible();
  await expect(approved.getByRole('listitem').filter({ hasText: ADDED })).toContainText('Added by Anita Desai');

  // Remove asks first, in place
  await panel.getByRole('button', { name: `Remove ${ADDED}` }).click();
  await expect(panel).toContainText('Links set by hand in Integrations stay.');
  await panel.getByRole('button', { name: 'Remove alias' }).click();
  await expect(toast(page, `Alias removed · ${ADDED}`)).toBeVisible();
  await expect(approved.getByRole('listitem').filter({ hasText: ADDED })).toHaveCount(0);

  await modal.getByRole('button', { name: 'Cancel' }).click();
});

test('HR: an address of someone else is refused with 409; no panel for a user without a profile', async ({ page }) => {
  await signIn(page, DEMO.admin);

  const priya = await editUser(page, 'Priya Shah');
  const panel = priya.locator('[data-test="aliases-panel"]');

  await panel.getByLabel('Add an alias').fill(KEEP);
  await panel.getByRole('button', { name: 'Add alias' }).click();
  await expect(panel).toContainText('This e-mail address already belongs to someone.');
  await expect(panel.getByRole('list', { name: 'Approved aliases' })).toHaveCount(0);
  await priya.getByRole('button', { name: 'Cancel' }).click();

  // Rahul has no performance profile: nothing to alias
  const rahul = await editUser(page, 'Rahul Nair');

  await expect(rahul.getByLabel('Full name')).toBeVisible();
  await expect(rahul.locator('[data-test="aliases-panel"]')).toHaveCount(0);
  await rahul.getByRole('button', { name: 'Cancel' }).click();

  // neither has Anita, the Admin herself

  await page.goto('/profile');
  await expect(page.locator('[data-test="no-profile"]')).toBeVisible();
  await expect(page.getByRole('button', { name: 'Propose alias' })).toHaveCount(0);
});

test('Employee: the approval notification opens My profile, with the approved alias and the rejection', async ({ page }) => {
  await signIn(page, PROPOSER.email);
  await page.getByRole('button', { name: /^Notifications/ }).click();
  await page.getByRole('dialog', { name: 'Notifications' }).getByRole('button', { name: /Your proposed e-mail alias was approved/ }).click();
  await expect(page).toHaveURL(/\/profile$/);

  const list = card(page, 'E-mail aliases').getByRole('list', { name: 'Your e-mail aliases and proposals' });

  await expect(list.getByRole('listitem').filter({ hasText: KEEP })).toContainText('Approved by Anita Desai');
  await expect(list.getByRole('listitem').filter({ hasText: KEEP })).toContainText('counts for you');
  await expect(list.getByRole('listitem').filter({ hasText: DROP })).toContainText('Rejected by Anita Desai');
  await expect(list.getByRole('listitem').filter({ hasText: DROP })).toContainText('Shared team mailbox');
  await expect(list.getByRole('listitem').filter({ hasText: ADDED })).toHaveCount(0);
});

test('Manager: Edit user has no alias panel (users.team only)', async ({ page }) => {
  await signIn(page, DEMO.manager);

  const modal = await editUser(page, 'Priya Shah');

  await expect(modal.getByLabel('Full name')).toBeVisible();
  await expect(modal.locator('[data-test="aliases-panel"]')).toHaveCount(0);
  await modal.getByRole('button', { name: 'Cancel' }).click();
});
