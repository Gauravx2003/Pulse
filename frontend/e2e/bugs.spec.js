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

  // the Support sub-tab: one card for the tickets, on All (every ticket taken, whenever resolved)
  await page.getByRole('tab', { name: 'Support' }).click();
  await expect(card(page, 'Support tickets').locator('li').filter({ hasText: 'SUP-8812' })).toContainText('CSAT 5 / 5');
  await expect(card(page, 'Support tickets taken')).toHaveCount(0);
  await expect(card(page, 'Behind the numbers')).toHaveCount(0);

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

  await page.goto('/bugs-support?view=support');

  const ticket = card(page, 'Support tickets').locator('li').filter({ hasText: 'SUP-8872' });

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

test('the Support tab\'s donut splits the team\'s support hours by person, and a slice opens them', async ({ page }) => {
  await page.route(/\/api\/v1\/bugs\/team(\?|$)/, async (route) => {
    const res = await route.fetch().catch(() => null);
    // a request the page dropped (it moved on) has no answer to change
    const json = res && (await res.json().catch(() => null));

    if (!json) {
      return route.fallback().catch(() => {});
    }

    const hours = [12.5, 0, 4, 30, 1, 2, 3, 5, 6, 7];

    // ten people: those with hours, most first, at most eight slices with the rest as "Others"
    json.people = json.people.slice(0, 8).concat(json.people.slice(0, 2).map((p, i) => ({ ...p, id: `extra-${i}`, name: `Extra ${i + 1}` })));
    json.people = json.people.map((p, i) => ({ ...p, stats: { ...p.stats, supH: hours[i] } }));
    await route.fulfill({ response: res, json });
  });

  await signIn(page, DEMO.manager);
  await page.goto('/bugs-support?view=support');

  const pie = card(page, /^Support hours by person · /);
  const legend = pie.getByRole('list', { name: 'Support hours by person, as a list' });

  await expect(pie.locator('[data-test="pie-slice"]')).toHaveCount(8);
  // 9 people with hours: the seven with most, then the other two as one
  await expect(legend.locator('li')).toHaveCount(8);
  await expect(legend.locator('li').first()).toContainText('30 h');
  await expect(legend.locator('li').nth(1)).toContainText('12.5 h');
  await expect(legend.locator('li').last()).toContainText('Others (2)');
  await expect(legend.locator('li').last()).toContainText('3 h');
  await expect(pie).toContainText('70.5 h');

  // focus (or hover) shows the share; a person's slice opens them
  await pie.locator('[data-test="pie-slice"]').first().focus();
  await expect(pie.locator('[data-test="pie-tip"]')).toContainText('30 h · 43%');
  await pie.locator('[data-test="pie-slice"]').nth(1).focus();
  await page.keyboard.press('Enter');
  await expect(page).toHaveURL(/tab=person/);
});

test('the Person tab has one Support tickets card: the tiles\' lists, and All with Resolve, badges and CSAT', async ({ page }) => {
  const t = (key, extra) => ({ key, title: `Ticket ${key}`, customer: 'Customer A', openedOn: '2026-09-10', status: 'Open', waiting: false, tiles: {}, ...extra });

  await page.route(/\/api\/v1\/bugs\/people\/[^/?]+(\?|$)/, async (route) => {
    const res = await route.fetch().catch(() => null);
    const json = res && (await res.json().catch(() => null));

    if (!json) {
      return route.fallback().catch(() => {});
    }

    json.tickets = [
      t('SUP-1', { tiles: { active: true, hours: true }, hours: 3, hoursSource: 'logged', howTaken: 'Assigned by Person B' }),
      t('SUP-2', { waiting: true, statusName: 'Waiting', tiles: { waiting: true } }),
      t('SUP-3', { status: 'Resolved', resolvedOn: '2026-09-20', csat: 4, hours: 2, selfPicked: true, tiles: { resolved: true, hours: true }, hoursSource: 'devWindow' }),
      // resolved before the period: only under All
      t('SUP-4', { status: 'Resolved', resolvedOn: '2026-06-02', openedOn: '2026-06-01' }),
    ];
    await route.fulfill({ response: res, json });
  });

  await signIn(page, DEMO.employee);
  await page.goto('/bugs-support?view=support');

  const tickets = card(page, 'Support tickets');
  const keys = tickets.locator('li .pl-key');
  const tabs = tickets.getByRole('tablist', { name: 'Filter support tickets' });

  await expect(card(page, 'Support tickets taken')).toHaveCount(0);
  await expect(card(page, 'Behind the numbers')).toHaveCount(0);

  // starts on All: every ticket taken, whenever resolved
  await expect(tabs.getByRole('tab', { selected: true })).toContainText('All');
  await expect(keys).toHaveText(['SUP-1', 'SUP-2', 'SUP-3', 'SUP-4']);

  const one = tickets.locator('li').filter({ hasText: 'SUP-1' });
  const three = tickets.locator('li').filter({ hasText: 'SUP-3' });

  await expect(one).toContainText('Assigned');
  await expect(one).toContainText('Assigned by Person B');
  await expect(one.getByRole('button', { name: 'Resolve' })).toBeVisible();
  await expect(tickets.locator('li').filter({ hasText: 'SUP-2' })).toContainText('Waiting on customer');
  await expect(three).toContainText('Self-picked');
  await expect(three).toContainText('CSAT 4 / 5');
  await expect(three).toContainText('2 h');

  // a tile opens its own list
  await page.getByRole('group', { name: 'Support' }).locator('.pl-stat').filter({ hasText: 'Resolved' }).click();
  await expect(tabs.getByRole('tab', { selected: true })).toContainText('Resolved');
  await expect(keys).toHaveText(['SUP-3']);

  await tabs.getByRole('tab', { name: /Hours/ }).click();
  await expect(keys).toHaveText(['SUP-1', 'SUP-3']);
  await expect(tickets).toContainText('Total 5 h');

  // Resolve opens the modal
  await tabs.getByRole('tab', { name: /^Active/ }).click();
  await expect(keys).toHaveText(['SUP-1']);
  await tickets.getByRole('button', { name: 'Resolve' }).click();
  await expect(page.getByRole('dialog', { name: 'Resolve SUP-1' })).toBeVisible();
});

test('the team\'s Support tab has no People table: the hours donut stands in for it', async ({ page }) => {
  await signIn(page, DEMO.manager);
  await page.goto('/bugs-support?view=support');

  await expect(card(page, /^Support hours by person · /)).toBeVisible();
  await expect(page.getByRole('table', { name: 'Support by person' })).toHaveCount(0);
  await expect(card(page, 'People')).toHaveCount(0);
  await expect(card(page, 'Behind the numbers')).toBeVisible();

  // the Bugs tab keeps its People table
  await page.getByRole('tab', { name: 'Bugs' }).click();
  await expect(page.getByRole('table', { name: 'Bugs by person' })).toBeVisible();
});
