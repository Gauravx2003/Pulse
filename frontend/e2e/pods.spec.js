import { expect, test } from '@playwright/test';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';
import { hours, num } from '../src/modules/work/presentation.js';
import { seed } from '../src/modules/utilization/pods/podMock.js';
import {
  availableForMore,
  contributionMatrix,
  effortByOwner,
  effortDistribution,
  headcount,
  memberDetail,
  memberHeatmap,
  memberIds,
  memberTable,
  podEffort,
  podItems,
  podRow as podFigures,
  unassignedWork,
} from '../src/modules/utilization/pods/podMetrics.js';
import { band } from '../src/modules/work/presentation.js';
import { jqlPreview, ownershipMatches } from '../src/modules/utilization/pods/podStore.js';
import { capacityFit, NO_FIT_OPTIONS, teamFor } from '../src/modules/utilization/pods/podTeamAdapter.js';

/**
 * Change pod-utilization-prototype: the People / PODs switch on Team utilization and the PODs prototype, as
 * rahul@ (Manager) on the demo seed (Sprint 43 active). The PODs view runs on mock data kept in localStorage,
 * which every test clears first.
 *
 * Revision (groups 11–13): each task adds its tests here as it rebuilds its screen; the first prototype's
 * allocation-based tests are gone with it.
 */
const STORAGE_KEY = 'pulse.demo.podUtilization.v2';
const ACTIVE = 's:S43';

const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const viewTabs = (page) => page.getByRole('tablist', { name: 'Utilization view' });
const demoNotice = (page) => page.locator('.pl-alert').filter({ hasText: 'Demo data' });
const comparison = (page) => page.getByRole('table', { name: 'PODs' });

/** The seeded model of a period, computed by the same pure functions the screen uses (the live sprint by default). */
function seededModel(periodKey = ACTIVE) {
  const { employees, pods, memberships } = seed();

  return { employees, pods, memberships, team: teamFor(periodKey, [], { activeSprint: ACTIVE }) };
}

/**
 * People's forecast tooltip (`heatmapPresentation.forecastTip`, which Node cannot load here: it imports the API client
 * through `push.js`), line for line, for a forecast with no excluded days.
 */
function forecastTipLines(cell, f) {
  const issues = f.issues ?? [];

  return [
    `Forecast · ${num(cell.value, 0)}% (${num(f.remainingHours)} h remaining ÷ ${num(f.capacityHoursLeft)} h capacity left)`,
    ...issues.slice(0, 3).map((i) => `${i.key} — ${num(i.remainingHours)} h`),
    ...(issues.length ? [] : ['No open issues']),
    ...(issues.length > 3 ? [`+${issues.length - 3} more`] : []),
  ];
}

const cardOf = (page, title) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { name: title, exact: true }) });

async function openTeamUtilization(page) {
  await signIn(page, DEMO.manager);
  await page.evaluate((key) => localStorage.removeItem(key), STORAGE_KEY);
  await page.goto('/team-utilization');
  await expect(h1(page, 'Platform team · Sprint 43')).toBeVisible();
}

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('switch: PODs shows the notice and the overview, survives a reload, and Back leaves a detail', async ({ page }) => {
  await openTeamUtilization(page);

  await expect(viewTabs(page).getByRole('tab', { name: 'People' })).toHaveAttribute('aria-selected', 'true');
  await expect(page.getByRole('button', { name: 'Set active sprint' })).toBeVisible();

  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  await expect(page).toHaveURL(/[?&]view=pods/);
  await expect(h1(page, /^PODs · Sprint 43/)).toBeVisible();
  await expect(page.locator('.pl-hdr .pl-eyebrow')).toHaveText('Manager view · Demo data');
  await expect(page.getByRole('button', { name: 'Set active sprint' })).toHaveCount(0);
  await expect(demoNotice(page)).toContainText('not drawn from Jira or Pulse records');
  await expect(comparison(page)).toContainText('RUM / APM');
  await expect(comparison(page)).toContainText('Logs');
  await expect(comparison(page)).toContainText('Network Monitoring');

  // a reload stays on PODs
  await page.reload();
  await expect(h1(page, /^PODs · Sprint 43/)).toBeVisible();
  await expect(demoNotice(page)).toBeVisible();

  // leaving the screen and coming back keeps the session's choice
  await page.goto('/team-utilization');
  await expect(page).toHaveURL(/[?&]view=pods/);
  await expect(h1(page, /^PODs · Sprint 43/)).toBeVisible();

  // a detail, then browser Back returns to the overview
  await comparison(page).getByRole('row', { name: /Logs/ }).click();
  await expect(page).toHaveURL(/[?&]pod=/);
  await expect(page.getByRole('button', { name: 'Back to PODs' })).toBeVisible();
  await page.goBack();
  await expect(page).not.toHaveURL(/[?&]pod=/);
  await expect(comparison(page)).toBeVisible();

  // an unknown POD id falls back to the overview
  await page.goto('/team-utilization?view=pods&pod=nope');
  await expect(comparison(page)).toBeVisible();
  await expect(page.getByRole('button', { name: 'Back to PODs' })).toHaveCount(0);

  // Shared resources sits in the query too
  await page.getByRole('tablist', { name: 'PODs section' }).getByRole('tab', { name: 'Shared resources' }).click();
  await expect(page).toHaveURL(/[?&]tab=shared/);

  // People still shows its own KPIs and table after switching back
  await viewTabs(page).getByRole('tab', { name: 'People' }).click();
  await expect(page).not.toHaveURL(/view=pods/);
  await expect(h1(page, 'Platform team · Sprint 43')).toBeVisible();
  await expect(page.locator('.pl-hdr .pl-eyebrow')).toHaveText('Manager view');
  await expect(page.getByRole('group', { name: 'Team this sprint' }).locator('.pl-stat')).toHaveCount(4);
  await expect(page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: 'People', exact: true }) })).toBeVisible();
  await expect(demoNotice(page)).toHaveCount(0);
});

test('switch: Reset demo data asks first, then restores the three seeded PODs', async ({ page }) => {
  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  await page.getByRole('button', { name: 'Reset demo data' }).click();

  const dialog = page.getByRole('dialog', { name: 'Reset demo data' });

  await expect(dialog).toBeVisible();
  await dialog.getByRole('button', { name: 'Reset' }).click();
  await expect(dialog).toHaveCount(0);
  await expect(comparison(page).locator('tbody tr')).toHaveCount(3);
});

test('overview: KPIs match the metrics, three PODs with no FTE, allocation or utilization column, the lists, and the drill-downs', async ({ page }) => {
  const model = seededModel();
  const people = headcount(model);
  const attributed = Object.values(effortByOwner(model).pods).reduce((s, h) => s + h, 0);
  const available = availableForMore(model);
  const tickets = unassignedWork(model);

  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  const tiles = page.getByRole('group', { name: 'PODs this period' }).locator('.pl-stat');

  await expect(tiles.locator('.pl-eyebrow')).toHaveText(['Active PODs', 'Unique members', 'Attributed effort', 'Available for more work', 'Unassigned items']);
  await expect(tiles.locator('.pl-stat-value')).toHaveText([
    num(people.activePods, 0),
    num(people.uniqueMembers, 0),
    `${num(attributed)}h`,
    num(available.length, 0),
    num(tickets.length, 0),
  ]);

  // three PODs, by name, and no FTE, allocation or POD utilization column
  const table = comparison(page);

  await expect(table.locator('tbody tr td:first-child')).toHaveText(['Logs', 'Network Monitoring', 'RUM / APM']);
  await expect(table.locator('thead th')).toHaveText([
    'POD',
    'Dedicated',
    'Shared',
    'Attributed effort',
    'Committed / completed',
    'Completion',
    'Remaining',
    'Unassigned',
    'Blocked',
    'Production bugs',
  ]);

  for (const banned of [/FTE/, /Allocation/i, /Utilization/i, /Capacity/i]) {
    await expect(table.locator('thead th').filter({ hasText: banned })).toHaveCount(0);
  }

  // Available for more work: forecast below 60%, by name
  await expect(page.getByRole('table', { name: 'People available for more work' }).locator('tbody tr td:first-child')).toHaveText(available.map((p) => p.name));

  // an unassigned row opens its drawer; closing it assigns nothing
  const ticket = tickets.find((t) => t.podId === 'rum' && t.estimated);
  const queue = page.getByRole('table', { name: 'Unassigned work' });

  await expect(queue.locator('tbody tr')).toHaveCount(tickets.length);
  await queue.getByRole('row', { name: new RegExp(ticket.key) }).click();

  const drawer = page.getByRole('dialog', { name: new RegExp(ticket.key) });

  await expect(drawer).toBeVisible();
  await expect(drawer).toContainText('RUM / APM');
  await expect(drawer).toContainText(hours(ticket.remainingHours));
  await drawer.getByRole('button', { name: 'Close' }).click();
  await expect(drawer).toHaveCount(0);
  await expect(queue.locator('tbody tr')).toHaveCount(tickets.length);

  // every card is labelled Demo
  for (const title of ['POD comparison', 'Available for more work', 'Unassigned work']) {
    await expect(page.locator('section.pl-card').filter({ hasText: title }).first().locator('.pl-card-actions')).toContainText('Demo');
  }

  await table.getByRole('row', { name: /Network Monitoring/ }).click();
  await expect(page).toHaveURL(/[?&]pod=net/);
  await expect(page.getByRole('button', { name: 'Back to PODs' })).toBeVisible();
});

test('overview: a closed sprint shows the live-sprint note, and its button opens the live sprint', async ({ page }) => {
  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();
  await expect(page.getByRole('table', { name: 'People available for more work' })).toBeVisible();

  await page.getByRole('combobox', { name: 'Period' }).selectOption('s:S42');
  await expect(h1(page, /^PODs · Sprint 42/)).toBeVisible();
  await expect(page.getByText('Forecast and capacity fit are shown for the live sprint (Sprint 43)')).toBeVisible();
  await expect(page.getByRole('table', { name: 'People available for more work' })).toHaveCount(0);
  await expect(page.getByRole('table', { name: 'Unassigned work' })).toHaveCount(0);

  await page.getByRole('button', { name: 'Open Sprint 43' }).click();
  await expect(h1(page, /^PODs · Sprint 43/)).toBeVisible();
  await expect(page.getByRole('table', { name: 'People available for more work' })).toBeVisible();
});

async function openManage(page) {
  await page.getByRole('button', { name: 'Manage PODs' }).click();

  const dialog = page.getByRole('dialog', { name: 'Manage PODs' });

  await expect(dialog).toBeVisible();

  return dialog;
}

const podRow = (page, name) => comparison(page).locator('tbody tr').filter({ has: page.locator('td:first-child', { hasText: name }) });

// columns of the comparison: POD, Dedicated, Shared, ...
const dedicatedCell = (page, name) => podRow(page, name).locator('td').nth(1);
const sharedCell = (page, name) => podRow(page, name).locator('td').nth(2);

test('manage: a Dedicated Logs member added to NET is Shared everywhere, survives a reload, and Reset restores three PODs', async ({ page }) => {
  const model = seededModel();
  const person = model.employees.find((e) => e.id === 'e02'); // Dedicated in Logs
  const after = { ...model, memberships: [...model.memberships, { podId: 'net', employeeId: 'e02' }] };
  const figures = (m) => Object.fromEntries(['logs', 'net'].map((id) => [id, podFigures(m, id)]));
  const before = figures(model);
  const next = figures(after);

  expect(next.logs.dedicated).toBe(before.logs.dedicated - 1);
  expect(next.logs.shared).toBe(before.logs.shared + 1);
  expect(next.net.shared).toBe(before.net.shared + 1);

  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();
  await expect(dedicatedCell(page, 'Logs')).toHaveText(String(before.logs.dedicated));

  const dialog = await openManage(page);

  await dialog.getByRole('combobox', { name: 'POD' }).selectOption('net');
  await expect(dialog.getByRole('textbox', { name: 'Name', exact: true })).toHaveValue('Network Monitoring');
  await dialog.getByRole('combobox', { name: 'Add member' }).selectOption('e02');

  // before saving, the row already reads as it will after the save: Shared, with Logs among the other PODs
  const row = dialog.getByRole('row', { name: new RegExp(person.name) });

  await expect(row).toContainText('Shared');
  await expect(row.locator('td').nth(4)).toHaveText('2');
  await row.locator('summary').click();
  await expect(row.locator('details li')).toHaveText(['Logs']);

  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect(dialog).toHaveCount(0);
  await expect(page.locator('.pl-toast')).toContainText('Saved · Network Monitoring');

  for (const id of ['logs', 'net']) {
    const name = model.pods.find((p) => p.id === id).name;

    await expect(dedicatedCell(page, name)).toHaveText(String(next[id].dedicated));
    await expect(sharedCell(page, name)).toHaveText(String(next[id].shared));
  }

  // Shared in Logs too
  const again = await openManage(page);

  await again.getByRole('combobox', { name: 'POD' }).selectOption('logs');
  await expect(again.getByRole('row', { name: new RegExp(person.name) })).toContainText('Shared');
  await again.getByRole('button', { name: 'Cancel' }).click();

  await page.reload();
  await expect(sharedCell(page, 'Network Monitoring')).toHaveText(String(next.net.shared));

  await page.getByRole('button', { name: 'Reset demo data' }).click();
  await page.getByRole('dialog', { name: 'Reset demo data' }).getByRole('button', { name: 'Reset' }).click();
  await expect(comparison(page).locator('tbody tr td:first-child')).toHaveText(['Logs', 'Network Monitoring', 'RUM / APM']);
  await expect(dedicatedCell(page, 'Logs')).toHaveText(String(before.logs.dedicated));
});

test('manage: the read-only project, the proposed field, the JQL and match count, a 0-match warning, and a duplicate value refused', async ({ page }) => {
  const model = seededModel();
  const logs = model.pods.find((p) => p.id === 'logs');
  const items = model.team.internal.period.items;

  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  const dialog = await openManage(page);

  await dialog.getByRole('combobox', { name: 'POD' }).selectOption('logs');
  await expect(dialog.getByRole('textbox', { name: 'Jira project' })).toHaveValue('MOTADATA');
  await expect(dialog.getByRole('textbox', { name: 'Jira project' })).toBeDisabled();
  await expect(dialog.getByTestId('proposed-field')).toContainText('Proposed Jira field');
  await expect(dialog.getByTestId('pod-jql')).toHaveText(jqlPreview(logs.owningPodValue));
  await expect(dialog.getByTestId('pod-jql')).toHaveText('project = MOTADATA AND "Owning POD" = "Logs"');
  await expect(dialog.getByTestId('jira-matches')).toContainText(`Matches ${ownershipMatches(logs.owningPodValue, items).length} mock items`);

  const value = dialog.getByRole('textbox', { name: 'Owning POD value' });

  await value.fill('Mobile Apps'); // no mock item carries it (Synthetics is the seeded unclaimed value)
  await expect(dialog.getByTestId('jira-matches')).toContainText('Matches 0 mock items');
  await expect(dialog.locator('.pl-alert', { hasText: 'No match' })).toBeVisible();

  // NET may not take Logs' value, whatever its case
  await dialog.getByRole('combobox', { name: 'POD' }).selectOption('net');
  await expect(dialog.locator('.pl-alert', { hasText: 'No match' })).toHaveCount(0);
  await value.fill('logs');
  await dialog.getByRole('button', { name: 'Save' }).click();
  await expect(dialog.getByRole('alert').filter({ hasText: 'already used by Logs' })).toBeVisible();
  await expect(dialog).toBeVisible();

  await dialog.getByRole('button', { name: 'Cancel' }).click();
  await expect(dialog).toHaveCount(0);

  const reopened = await openManage(page);

  await reopened.getByRole('combobox', { name: 'POD' }).selectOption('net');
  await expect(reopened.getByRole('textbox', { name: 'Owning POD value' })).toHaveValue(model.pods.find((p) => p.id === 'net').owningPodValue);
});

test('detail: the scenario 3 engineer reads 120% in every POD with People\'s tooltip, the band filter, and the Suggestion in Logs', async ({ page }) => {
  const model = seededModel();
  const e12 = model.employees.find((e) => e.id === 'e12');
  const row = memberHeatmap(model, 'rum').rows.find((r) => r.id === 'e12');
  const firstPlanned = row.cells.findIndex((c) => c.kind === 'planned');
  const tip = forecastTipLines(row.cells[firstPlanned], row.forecast);

  expect(row.forecast.excluded).toEqual([]);

  await openTeamUtilization(page);

  for (const pod of model.pods) {
    await page.goto(`/team-utilization?view=pods&pod=${pod.id}`);

    const heat = page.getByRole('region', { name: `Daily utilization of ${pod.name}’s members` });
    const heatRow = heat.locator('.pl-heat').filter({ has: page.getByRole('button', { name: `Open ${e12.name}'s overview` }) });
    const cells = heatRow.locator('.pl-heat-cell');

    await expect(cells).toHaveCount(row.cells.length);

    for (let i = firstPlanned; i < row.cells.length; i += 1) {
      await expect(cells.nth(i)).toHaveText('120%');
    }

    // the forecast cell's tooltip is People's, word for word
    await cells.nth(firstPlanned).hover();
    await expect(page.getByRole('tooltip').locator('div')).toHaveText(tip);

    const members = page.getByRole('table', { name: `Members of ${pod.name}`, exact: true });

    await expect(members.getByRole('row', { name: new RegExp(e12.name) })).toContainText('120%');
    await expect(members.getByRole('row', { name: new RegExp(e12.name) })).toContainText('Shared');
  }

  // the band filter: Under only
  await page.goto('/team-utilization?view=pods&pod=rum');

  const members = page.getByRole('table', { name: 'Members of RUM / APM', exact: true });
  const under = memberTable(model, 'rum').filter((r) => !r.person?.onboarding && band(r.person?.band).label === 'Under').map((r) => r.name);

  expect(under.length).toBeGreaterThan(0);
  await cardOf(page, 'Members').getByRole('combobox', { name: 'Band' }).selectOption('Under');
  await expect(members.locator('tbody tr td:first-child')).toHaveText(under.map((n) => new RegExp(`${n}$`)));
  await cardOf(page, 'Members').getByRole('button', { name: 'Clear' }).click();
  await expect(members.locator('tbody tr')).toHaveCount(memberTable(model, 'rum').length);
  await expect(page.getByText('Issue counts and hours show load, not productivity or performance.')).toBeVisible();

  // scenario 12: the per-POD rebalance suggestion in Logs, advisory, with no Jira link
  await page.goto('/team-utilization?view=pods&pod=logs');

  const suggestion = page.locator('.pl-alert', { hasText: 'Suggestion' });

  await expect(suggestion).toContainText(`from ${e12.name} (120%)`);
  await expect(suggestion).toContainText('New levels ≈ 100% and 83%');
  await expect(suggestion.getByRole('link')).toHaveCount(0);
  await expect(page.getByRole('table', { name: 'Unassigned work of Logs' })).toBeVisible();
});

test('detail: effort split, distribution and matrix agree with attributed effort, a Blocked filter that Clear undoes, and the item drawer', async ({ page }) => {
  const model = seededModel();
  const attributed = podEffort(model, 'logs').attributed;
  const logsItems = podItems(model, 'logs');
  const logsBlocked = logsItems.filter((i) => i.status === 'Blocked');

  expect(logsBlocked.length).toBeGreaterThan(0);
  expect(effortDistribution(model, 'logs').total).toBe(attributed);
  expect(contributionMatrix(model, 'logs').total).toBe(attributed);

  await openTeamUtilization(page);
  await page.goto('/team-utilization?view=pods&pod=logs');

  const kpis = page.getByRole('group', { name: 'Logs this period' });

  await expect(kpis.locator('.pl-stat').filter({ hasText: 'Attributed effort' }).locator('.pl-stat-value')).toHaveText(`${num(attributed)}h`);
  await expect(cardOf(page, 'POD effort distribution')).toContainText(`${hours(attributed)} of effort`);
  await expect(page.getByRole('table', { name: 'Cross-functional contribution to Logs' }).locator('tbody tr').last().locator('td').last()).toHaveText(hours(attributed));

  // the member table's Effort here column sums to the attributed effort
  const here = await page.getByRole('table', { name: 'Members of Logs', exact: true }).locator('tbody tr td:nth-child(11)').allTextContents();

  expect(Math.round(here.reduce((s, t) => s + Number(t.replace(/[^\d.]/g, '') || 0), 0) * 10) / 10).toBe(Math.round(attributed * 10) / 10);

  const items = page.getByRole('table', { name: 'Work items of Logs' });
  const card = page.locator('section.pl-card').filter({ has: items });

  await expect(items.locator('tbody tr')).toHaveCount(logsItems.length);
  await card.getByRole('combobox', { name: 'Status' }).selectOption('Blocked');
  await expect(items.locator('tbody tr')).toHaveCount(logsBlocked.length);
  await card.getByRole('button', { name: 'Clear' }).click();
  await expect(items.locator('tbody tr')).toHaveCount(logsItems.length);

  const first = items.locator('tbody tr').first();
  const key = (await first.locator('.pl-key').textContent()).trim();

  await first.click();

  const drawer = page.getByRole('dialog', { name: key });

  await expect(drawer).toBeVisible();
  await expect(drawer.getByRole('link')).toHaveCount(0);
});

test('detail: a closed sprint shows the live-sprint note and the badged contributor; every card is labelled Demo', async ({ page }) => {
  const closed = seededModel('s:S42');
  const contributor = memberTable(closed, 'net').find((r) => r.contributor);

  expect(contributor).toBeTruthy();

  await openTeamUtilization(page);
  await page.goto('/team-utilization?view=pods&pod=net');
  await expect(page.getByRole('button', { name: 'Back to PODs' })).toBeVisible();

  for (const c of await page.locator('section.pl-card').all()) {
    await expect(c.locator('.pl-card-actions')).toContainText('Demo');
  }
  // the wide member table scrolls inside its own area, never the page
  await expectNoHorizontalScroll(page);

  await page.getByRole('combobox', { name: 'Period' }).selectOption('s:S42');
  await expect(page.getByText('Forecast and capacity fit are shown for the live sprint (Sprint 43)')).toBeVisible();
  await expect(page.getByRole('button', { name: 'Back to PODs' })).toBeVisible();
  await expect(page.getByRole('table', { name: 'Unassigned work of Network Monitoring' })).toHaveCount(0);

  const members = page.getByRole('table', { name: 'Members of Network Monitoring', exact: true });

  await expect(members.locator('thead th')).toContainText(['Period utilization']);
  await expect(members.getByRole('row', { name: new RegExp(contributor.name) })).toContainText('Contributor');

  await page.getByRole('button', { name: 'Open Sprint 43' }).click();
  await expect(page.getByRole('table', { name: 'Unassigned work of Network Monitoring' })).toBeVisible();
});

test('member: the scenario 3 drawer reads People\'s forecast lines with RUM 6 h, Logs 18 h and NET 12 h, the same from every POD', async ({ page }) => {
  const model = seededModel();
  const e12 = model.employees.find((e) => e.id === 'e12');
  const detail = memberDetail(model, 'e12');

  await openTeamUtilization(page);
  await page.goto('/team-utilization?view=pods&pod=rum');
  await page.getByRole('table', { name: 'Members of RUM / APM', exact: true }).getByRole('row', { name: new RegExp(e12.name) }).click();

  const drawer = page.getByRole('dialog', { name: new RegExp(`${e12.name} · Forecast · 120%`) });

  await expect(drawer).toBeVisible();

  const formula = drawer.getByLabel('Calculation');

  await expect(formula).toContainText('Capacity left: 5 working days × 6 h focus = 30 h');
  await expect(formula).toContainText('36 h remaining ÷ 30 h capacity left = 120%');

  const byPod = drawer.getByRole('table', { name: 'Remaining hours by owning POD' });

  await expect(byPod.locator('tbody tr')).toHaveText([/^Logs.*18 h$/, /^Network Monitoring.*12 h$/, /^RUM \/ APM.*6 h$/]);

  // People's issue columns, plus the owning POD of each issue
  const issues = drawer.getByRole('table', { name: 'Open issues behind the forecast' });

  await expect(issues.locator('thead th')).toHaveText(['Key', 'Owning POD', 'Summary', 'Status', 'Due', 'Remaining']);
  await expect(issues.locator('tbody tr')).toHaveCount(detail.forecastIssues.length);

  // an issue opened from the drawer comes back to it when it closes
  const key = detail.forecastIssues[0].key;

  await issues.getByRole('row', { name: new RegExp(key) }).click();
  await expect(page.getByRole('dialog', { name: new RegExp(key) })).toBeVisible();
  await page.getByRole('dialog', { name: new RegExp(key) }).getByRole('button', { name: 'Close' }).click();
  await expect(drawer).toBeVisible();
  await drawer.getByRole('button', { name: 'Close' }).click();
  await expect(drawer).toHaveCount(0);

  // the same drawer from the Logs heatmap: one forecast in every POD
  await page.goto('/team-utilization?view=pods&pod=logs');
  await page.getByRole('region', { name: 'Daily utilization of Logs’s members' }).getByRole('button', { name: `Open ${e12.name}'s overview` }).click();
  await expect(drawer.getByLabel('Calculation')).toContainText('36 h remaining ÷ 30 h capacity left = 120%');
  await expect(drawer.getByRole('table', { name: 'Remaining hours by owning POD' }).locator('tbody tr')).toHaveCount(3);
});

test('member: the unestimated note, and a contributor\'s tickets listed apart from assigned ones', async ({ page }) => {
  const live = seededModel();
  const e16 = live.employees.find((e) => e.id === 'e16');
  const closed = seededModel('s:S42');
  const e06 = memberDetail(closed, 'e06');

  await openTeamUtilization(page);
  await page.goto('/team-utilization?view=pods&pod=rum');
  await page.getByRole('table', { name: 'Members of RUM / APM', exact: true }).getByRole('row', { name: new RegExp(e16.name) }).click();
  await expect(page.getByTestId('unestimated-note')).toHaveText('1 open issue without an estimate counts as 0 h — this forecast may be understated');
  await page.getByRole('dialog', { name: new RegExp(e16.name) }).getByRole('button', { name: 'Close' }).click();

  await page.goto('/team-utilization?view=pods&pod=net');
  await page.getByRole('combobox', { name: 'Period' }).selectOption('s:S42');
  await page.getByRole('table', { name: 'Members of Network Monitoring', exact: true }).getByRole('row', { name: new RegExp(e06.name) }).click();

  const drawer = page.getByRole('dialog', { name: new RegExp(e06.name) });

  await expect(drawer).toContainText('The forecast is shown for the live sprint only.');
  await expect(drawer.getByRole('table', { name: 'Contributed to without being the assignee' }).locator('tbody tr')).toHaveCount(e06.contributedNotAssigned.length);
  await expect(drawer.getByRole('table', { name: 'Contribution by owning POD' })).toContainText('Network Monitoring');
  if (e06.completed.length) {
    await expect(drawer.getByRole('table', { name: 'Completed items' }).locator('tbody tr')).toHaveCount(e06.completed.length);
  } else {
    await expect(drawer).toContainText('No item completed in this period.');
  }
});

/** The capacity fit the drawer shows for a seeded ticket of the live sprint. */
function seededFit(model, key, hours = null) {
  const ticket = unassignedWork(model).find((t) => t.key === key);

  return capacityFit(model.team, key, hours, ticket.podId, { memberIds: ticket.podId ? memberIds(model, ticket.podId) : [], includeAll: !ticket.podId });
}

async function openTicket(page, key) {
  await page.getByRole('table', { name: 'Unassigned work' }).getByRole('row', { name: new RegExp(key) }).click();

  const drawer = page.getByRole('dialog', { name: new RegExp(key) });

  await expect(drawer).toBeVisible();

  return drawer;
}

const SCENARIO_5 = 'MOTADATA-7189'; // 12 h RUM ticket: three offered, e04 Best capacity fit
const SCENARIO_6 = 'MOTADATA-7194'; // 36 h Logs ticket: no one stays at or under 100%
const UNESTIMATED = 'MOTADATA-7200'; // NET ticket with no estimate

test('assign: the scenario 5 ticket lists members in free-capacity order with one Best capacity fit, and the hours recalculate', async ({ page }) => {
  const model = seededModel();
  const fit = seededFit(model, SCENARIO_5);
  const fit24 = seededFit(model, SCENARIO_5, 24);
  const name = (id) => model.employees.find((e) => e.id === id).name;

  expect(fit.free.map((c) => c.id)).toEqual(['e04', 'e16', 'e05']);
  expect(fit.best).toBe('e04');

  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  const drawer = await openTicket(page, SCENARIO_5);
  const offered = drawer.getByRole('list', { name: 'Free for more work', exact: true }).locator('> li');

  await expect(drawer).toContainText('Capacity fit — suggestions only. RM or the POD lead decides.');
  await expect(drawer.getByRole('spinbutton', { name: 'Hours to try' })).toHaveValue('12');
  await expect(offered.locator('strong')).toHaveText(fit.free.map((c) => name(c.id)));
  await expect(drawer.getByText('Best capacity fit', { exact: true })).toHaveCount(1);
  await expect(offered.first()).toContainText('Best capacity fit');
  // scenario 1: 20% → 60%, 24 h → 12 h free
  await expect(offered.first()).toContainText('30 h capacity left · 6 h remaining · +12 h → 18 h, 60% · 12 h free');
  await expect(offered.first().locator('.cells .pl-heat-cell')).toHaveCount(fit.free[0].cells.length);

  // members not free are listed apart, with their reason
  const notFree = drawer.getByRole('list', { name: 'Not free for more work' }).locator('> li');

  await expect(notFree).toHaveCount(fit.notFree.length);
  await expect(notFree.filter({ hasText: name('e13') })).toContainText('Finish overdue work first');
  await expect(notFree.filter({ hasText: name('e14') })).toContainText('On an onboarding plan');

  // 12 → 24 h: every projection and label recalculates
  await drawer.getByRole('spinbutton', { name: 'Hours to try' }).fill('24');
  await expect(offered.locator('strong')).toHaveText(fit24.free.map((c) => name(c.id)));

  for (const [i, c] of fit24.free.entries()) {
    await expect(offered.nth(i)).toContainText(c.line);
  }

  await expect(drawer.getByText('Best capacity fit', { exact: true })).toHaveCount(0);
  await expect(offered.first()).toContainText('Available for assignment');
});

test('assign: the scenario 6 ticket shows the no-fit alert, an unestimated ticket needs hours, and closing assigns nothing', async ({ page }) => {
  const model = seededModel();
  const tickets = unassignedWork(model);

  expect(seededFit(model, SCENARIO_6).noFit).toBe(true);

  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  let drawer = await openTicket(page, SCENARIO_6);
  const alert = drawer.locator('.pl-alert', { hasText: 'No capacity fit' });

  await expect(alert).toContainText('No member has enough capacity left in the sprint');

  for (const option of NO_FIT_OPTIONS) {
    await expect(alert).toContainText(option);
  }

  await drawer.getByRole('button', { name: 'Close' }).click();

  // no estimate: no projection until RM enters hours
  drawer = await openTicket(page, UNESTIMATED);
  await expect(drawer).toContainText('No estimate: the forecast would count this ticket as 0 h');
  await expect(drawer.getByRole('spinbutton', { name: 'Hours to try' })).toHaveValue('');
  await expect(drawer.getByRole('button', { name: /^Simulate for/ }).first()).toBeDisabled();
  await expect(drawer.getByText('Best capacity fit', { exact: true })).toHaveCount(0);
  await drawer.getByRole('spinbutton', { name: 'Hours to try' }).fill('8');
  await expect(drawer.getByText('Best capacity fit', { exact: true })).toHaveCount(1);
  await expect(drawer.getByRole('button', { name: /^Simulate for/ }).first()).toBeEnabled();

  // Simulate, then Cancel in the confirm, then close: nothing is assigned
  await drawer.getByRole('button', { name: /^Simulate for/ }).first().click();

  const confirm = page.getByRole('dialog', { name: 'Simulate assignment' });

  await expect(confirm).toContainText('A simulation only: nothing changes in Jira.');
  await confirm.getByRole('button', { name: 'Cancel' }).click();
  await drawer.getByRole('button', { name: 'Close' }).click();
  await expect(drawer).toHaveCount(0);
  await expect(page.getByRole('table', { name: 'Unassigned work' }).locator('tbody tr')).toHaveCount(tickets.length);
  expect(await page.evaluate((key) => JSON.parse(localStorage.getItem(key) ?? '{"assignments":[]}').assignments?.length ?? 0, STORAGE_KEY)).toBe(0);
});

test('assign: confirming simulates the ticket with a toast and a log entry, and Undo returns it', async ({ page }) => {
  const model = seededModel();
  const tickets = unassignedWork(model);
  const e04 = model.employees.find((e) => e.id === 'e04');

  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  const drawer = await openTicket(page, SCENARIO_5);

  await drawer.getByRole('button', { name: `Simulate for ${e04.name}` }).click();

  const confirm = page.getByRole('dialog', { name: 'Simulate assignment' });

  await expect(confirm).toContainText('Forecast 20% (Under) → 60% (Healthy); free 24 h → 12 h');
  await confirm.getByRole('button', { name: 'Simulate' }).click();
  await expect(page.locator('.pl-toast')).toContainText(`Simulated: ${SCENARIO_5} for ${e04.name}`);
  await expect(drawer.locator('.pl-alert', { hasText: 'Simulated' })).toContainText(`Simulated for ${e04.name} with 12 h`);

  const log = drawer.getByRole('list', { name: 'Simulated assignments' });

  await expect(log.locator('li')).toHaveCount(1);
  await expect(log).toContainText(`${SCENARIO_5}`);
  await expect(log).toContainText(`→ ${e04.name} · 12 h`);
  await expect(page.getByRole('table', { name: 'Unassigned work' }).locator('tbody tr')).toHaveCount(tickets.length - 1);

  await log.getByRole('button', { name: `Undo ${SCENARIO_5}` }).click();
  await expect(drawer.getByRole('list', { name: 'Free for more work', exact: true })).toBeVisible();
  await expect(drawer).toContainText('None yet.');
  await expect(page.getByRole('table', { name: 'Unassigned work' }).locator('tbody tr')).toHaveCount(tickets.length);
});

test('demo flow: overview → POD → member forecast → ticket → capacity fit → confirm → the new forecast everywhere → another POD sees it → Undo', async ({ page }) => {
  const model = seededModel();
  const dov = model.employees.find((e) => e.id === 'e04'); // scenario 1: Dedicated in RUM, 20% (6 h of 30 h)
  const before = memberHeatmap(model, 'rum').rows.find((r) => r.id === 'e04');
  const logged = before.cells.filter((c) => c.kind === 'logged').map((c) => `${num(c.value, 0)}%`);
  const tickets = unassignedWork(model);

  await openTeamUtilization(page);
  await viewTabs(page).getByRole('tab', { name: 'PODs' }).click();

  const available = page.getByRole('table', { name: 'People available for more work' });

  await expect(available.getByRole('row', { name: new RegExp(dov.name) })).toContainText('20%');

  // the POD and the member's forecast
  await comparison(page).getByRole('row', { name: /RUM \/ APM/ }).click();

  const members = page.getByRole('table', { name: 'Members of RUM / APM', exact: true });
  const heatRow = page
    .getByRole('region', { name: 'Daily utilization of RUM / APM’s members' })
    .locator('.pl-heat')
    .filter({ has: page.getByRole('button', { name: `Open ${dov.name}'s overview` }) });
  const cells = heatRow.locator('.pl-heat-cell');
  const expectCells = async (forecast) => {
    await expect(cells).toHaveText([...logged, ...Array(before.cells.length - logged.length).fill(forecast)]);
  };

  await expect(members.getByRole('row', { name: new RegExp(dov.name) })).toContainText('20%');
  await expectCells('20%');

  await members.getByRole('row', { name: new RegExp(dov.name) }).click();

  const memberDrawer = page.getByRole('dialog', { name: new RegExp(`${dov.name} · Forecast`) });

  await expect(memberDrawer.getByLabel('Calculation')).toContainText('6 h remaining ÷ 30 h capacity left = 20%');
  await memberDrawer.getByRole('button', { name: 'Close' }).click();

  // the unassigned ticket, its capacity fit, and the confirmed simulation
  await page.getByRole('table', { name: 'Unassigned work of RUM / APM' }).getByRole('row', { name: new RegExp(SCENARIO_5) }).click();

  const assign = page.getByRole('dialog', { name: new RegExp(SCENARIO_5) });
  const offered = assign.getByRole('list', { name: 'Free for more work', exact: true }).locator('> li');

  await expect(offered.first()).toContainText(dov.name);
  await expect(offered.first()).toContainText('Best capacity fit');
  await assign.getByRole('button', { name: `Simulate for ${dov.name}` }).click();
  await page.getByRole('dialog', { name: 'Simulate assignment' }).getByRole('button', { name: 'Simulate' }).click();
  await expect(page.locator('.pl-toast')).toContainText(`Simulated: ${SCENARIO_5} for ${dov.name}`);
  await assign.getByRole('button', { name: 'Close' }).click();

  // the new forecast: heatmap forecast cells, table and drawer; logged cells unchanged
  await expectCells('60%');
  await expect(members.getByRole('row', { name: new RegExp(dov.name) })).toContainText('60%');
  await expect(page.getByRole('table', { name: 'Unassigned work of RUM / APM' }).getByRole('row', { name: new RegExp(SCENARIO_5) })).toHaveCount(0);
  await members.getByRole('row', { name: new RegExp(dov.name) }).click();
  await expect(memberDrawer.getByLabel('Calculation')).toContainText('18 h remaining ÷ 30 h capacity left = 60%');
  await expect(memberDrawer.getByRole('table', { name: 'Open issues behind the forecast' }).getByRole('row', { name: new RegExp(SCENARIO_5) })).toContainText('Simulated');
  await memberDrawer.getByRole('button', { name: 'Close' }).click();

  // the overview: Dov crossed 60%, so is no longer available; the ticket left the queue
  await page.getByRole('button', { name: 'Back to PODs' }).click();
  await expect(available.getByRole('row', { name: new RegExp(dov.name) })).toHaveCount(0);
  await expect(page.getByRole('table', { name: 'Unassigned work' }).locator('tbody tr')).toHaveCount(tickets.length - 1);

  // a ticket in another POD sees the new forecast: 60% and 12 h free, not free for more work
  const other = await openTicket(page, 'MOTADATA-7198');

  await other.getByRole('switch', { name: /Include other people/ }).check();

  const dovRow = other.getByRole('list', { name: 'Not free for more work' }).locator('> li').filter({ hasText: dov.name });

  await expect(dovRow).toContainText('Forecast at or above 60%');
  await expect(dovRow).toContainText('Forecast 60% · 12 h free now · 30 h capacity left · 18 h remaining');

  // Undo from the log restores the ticket and the earlier forecast
  await other.getByRole('list', { name: 'Simulated assignments' }).getByRole('button', { name: `Undo ${SCENARIO_5}` }).click();
  await expect(other).toContainText('None yet.');
  await other.getByRole('button', { name: 'Close' }).click();
  await expect(available.getByRole('row', { name: new RegExp(dov.name) })).toContainText('20%');
  await expect(page.getByRole('table', { name: 'Unassigned work' }).locator('tbody tr')).toHaveCount(tickets.length);

  await comparison(page).getByRole('row', { name: /RUM \/ APM/ }).click();
  await expectCells('20%');
  await expect(members.getByRole('row', { name: new RegExp(dov.name) })).toContainText('20%');
});

/** Every PODs card carries a Demo badge in its actions, and the page does not scroll sideways. */
async function expectDemoCardsWithoutScroll(page, where) {
  const cards = page.locator('section.pl-card');

  await expect(cards.first()).toBeVisible();

  for (const card of await cards.all()) {
    await expect(card.locator('.pl-card-actions'), `Demo badge on a card of ${where}`).toContainText('Demo');
  }

  await expectNoHorizontalScroll(page);
}

// Trimmed to the rebuilt screens; task 13.2 extends it to the detail, both drawers, Shared resources, Capacity and
// Manage PODs.
test('theme and scroll: the overview at laptop width, light and dark, labels each card Demo with no sideways scroll', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 });
  // the Admin (all.view): the API limits requests per user per minute, and the Manager's other suites run beside it
  await signIn(page, DEMO.admin);
  await page.evaluate((key) => localStorage.removeItem(key), STORAGE_KEY);
  await page.goto('/team-utilization?view=pods');
  await expect(h1(page, /^PODs · Sprint 43/)).toBeVisible();

  for (const theme of ['light', 'dark']) {
    if (theme === 'dark') {
      await page.getByRole('button', { name: 'Switch to dark theme' }).click();
      await expect(page.locator('html')).toHaveAttribute('data-theme', 'dark');
    }

    await page.goto('/team-utilization?view=pods');
    await expect(comparison(page)).toBeVisible();
    await expect(page.getByRole('group', { name: 'PODs this period' }).locator('.pl-stat .pl-badge', { hasText: 'Demo' })).toHaveCount(5);
    await expectDemoCardsWithoutScroll(page, `the overview (${theme})`);
  }
});
