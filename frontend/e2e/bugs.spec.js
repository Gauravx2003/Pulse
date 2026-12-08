import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn, signInViaApi } from './helpers.js';

/**
 * Task 12.2 and change bugs-support-live-redesign: Bugs & support against the real backend (demo seed, today
 * pinned to 28 Sep 2026), bugs listed by assignee. Priya picks up an unassigned bug and marks it resolved; Priya
 * resolves a ticket she took in the modal; Rahul's Team tab. No tab shows code-owner attribution or
 * disputes. The rows a test changes are put back first, so repeated runs pass.
 */
const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const toast = (page, text) => page.getByRole('status').filter({ hasText: text });

const ATTRIBUTION = /own code|in my code|in their code|fixed for others|dispute|blame|traced to/i;

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('Priya sees the bugs assigned to her, with no attribution', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/bugs-support');

  await expect(h1(page, 'Priya Shah')).toBeVisible();
  await expect(page.getByRole('tab', { name: 'Team' })).toHaveCount(0);
  await expect(page.getByRole('group', { name: 'Bugs and support' }).locator('.pl-stat')).toHaveCount(4);

  const open = card(page, 'Open bugs assigned to me');

  await expect(open.locator('li').filter({ hasText: 'BUG-4101' })).toBeVisible();
  await expect(open.locator('li').filter({ hasText: 'BUG-4050' })).toHaveCount(0);
  await expect(card(page, 'Open bugs to pick up').locator('li').filter({ hasText: 'BUG-4090' })).toBeVisible();
  await expect(card(page, 'Support tickets taken').locator('li').filter({ hasText: 'SUP-8812' })).toContainText('CSAT 5 / 5');

  await expect(page.locator('main')).not.toContainText(ATTRIBUTION);
  await expectNoHorizontalScroll(page);
});

test('Priya picks up an unassigned bug and marks it resolved', async ({ page }) => {
  sql("DELETE FROM bug_work WHERE bug_id IN (SELECT id FROM bugs WHERE key = 'BUG-4077')");
  sql("DELETE FROM extra_items WHERE detection_key LIKE 'proactivefix:BUG-4077:%'");

  await signIn(page, DEMO.employee);
  await page.goto('/bugs-support');

  await card(page, 'Open bugs to pick up').locator('li').filter({ hasText: 'BUG-4077' }).getByRole('button', { name: 'Pick up' }).click();
  await expect(toast(page, 'BUG-4077 picked up')).toBeVisible();

  const bug = card(page, 'Open bugs assigned to me').locator('li').filter({ hasText: 'BUG-4077' });

  await expect(bug).toContainText('Self-picked');
  await bug.getByRole('button', { name: 'Mark resolved' }).click();

  await expect(toast(page, 'BUG-4077 resolved')).toBeVisible();
  await expect(card(page, 'Open bugs assigned to me').locator('li').filter({ hasText: 'BUG-4077' })).toHaveCount(0);
});

test('Priya resolves a ticket she took with hours and a note', async ({ page }) => {
  sql("DELETE FROM ticket_work WHERE ticket_id IN (SELECT id FROM support_tickets WHERE key = 'SUP-8872')");
  sql("DELETE FROM extra_items WHERE detection_key LIKE 'support:SUP-8872:%'");

  // the screen has no queue any more (the tickets behind the tiles took its place): take the ticket through the API
  const { csrfToken } = await signInViaApi(page, DEMO.employee);
  const taken = await page.request.post('/api/v1/bugs/tickets/SUP-8872/take', { headers: { 'X-CSRF-Token': csrfToken } });

  expect(taken.status(), 'take SUP-8872').toBe(200);

  await page.goto('/bugs-support');

  const ticket = card(page, 'Support tickets taken').locator('li').filter({ hasText: 'SUP-8872' });

  await ticket.getByRole('button', { name: 'Resolve' }).click();

  const modal = page.getByRole('dialog', { name: 'Resolve SUP-8872' });

  await modal.getByLabel('Hours spent').fill('2');
  await modal.getByRole('button', { name: 'Resolve ticket' }).click();
  await expect(modal).toContainText('Add a resolution note.');

  await modal.getByLabel('Resolution note').fill('Moved the alert mailer to the priority queue');
  await modal.getByRole('button', { name: 'Resolve ticket' }).click();

  await expect(toast(page, 'SUP-8872 resolved · 2 h · points sent for manager confirmation')).toBeVisible();
  await expect(ticket).toContainText('Resolved');
  await expect(ticket).toContainText('CSAT — / 5');
  await expectNoHorizontalScroll(page);
});

test('Rahul sees the team: KPIs, people, the period table and the pools', async ({ page }) => {
  await signIn(page, DEMO.manager);
  await page.goto('/bugs-support');

  await expect(h1(page, 'Bugs & support · Platform team')).toBeVisible();

  const kpis = page.getByRole('group', { name: 'Team bugs and support' });

  await expect(kpis.locator('.pl-stat')).toHaveCount(4);
  await expect(kpis).toContainText(/\d+ unassigned · \d+ in production/);
  await expect(card(page, 'People').locator('tbody tr')).toHaveCount(8);
  await expect(card(page, 'Sprint by sprint').locator('tbody tr')).toHaveCount(6);
  await expect(card(page, 'Open bugs nobody has').locator('li').filter({ hasText: 'BUG-4090' })).toBeVisible();
  await expect(page.locator('main')).not.toContainText(ATTRIBUTION);

  await card(page, 'People').locator('tbody tr').filter({ hasText: 'Priya Shah' }).click();
  await expect(h1(page, 'Priya Shah')).toBeVisible();
  await expect(card(page, 'Culture credit')).toBeVisible();
  await expect(page.locator('main')).not.toContainText(ATTRIBUTION);
  await expectNoHorizontalScroll(page);
});

test('the team\'s Bugs people table sorts by column', async ({ page }) => {
  await signIn(page, DEMO.manager);
  await page.goto('/bugs-support');

  const people = page.getByRole('table', { name: 'Bugs by person' });
  const names = people.locator('tbody tr td:first-child');
  const opens = people.locator('tbody tr td:nth-child(2)');

  await expect(names).not.toHaveCount(0);

  await people.getByRole('button', { name: 'Person' }).click();
  await expect(people.getByRole('columnheader', { name: 'Person' })).toHaveAttribute('aria-sort', 'ascending');

  const sorted = async (cells, order) => {
    const values = await cells.allTextContents();
    const keys = order === 'text' ? values : values.map(Number);

    return JSON.stringify(keys) === JSON.stringify([...keys].sort(order === 'text' ? (a, b) => a.localeCompare(b) : order === 'desc' ? (a, b) => b - a : (a, b) => a - b));
  };

  await expect.poll(() => sorted(names, 'text')).toBe(true);

  // numbers sort largest first, and a second click reverses
  await people.getByRole('button', { name: 'Open bugs' }).click();
  await expect.poll(() => sorted(opens, 'desc')).toBe(true);
  await people.getByRole('button', { name: 'Open bugs' }).click();
  await expect.poll(() => sorted(opens, 'asc')).toBe(true);
});
