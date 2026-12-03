import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Task 8.4: Overview and Work items as priya@ (Employee) and rahul@ (Manager) against the real backend
 * (demo seed, today pinned to 28 Sep 2026, Sprint 43 active), following reference 7.1 and 7.2 "Screen
 * detail": KPIs, the overload alert, needs attention, period controls, filters and search, the issue
 * drawer and Nudge on Slack. Nudges of an earlier run are cleared first, since the server allows one per
 * issue and sender a day.
 */
const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const drawer = (page) => page.getByRole('dialog');
const toast = (page, text) => page.getByRole('status').filter({ hasText: text });

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test.describe('Overview', () => {
  test('Priya sees the live sprint: alert, KPIs and the issues that need attention', async ({ page }) => {
    await signIn(page, DEMO.employee);
    await page.goto('/overview');

    await expect(h1(page, 'Priya Shah')).toBeVisible();
    await expect(page.locator('.pl-hdr .pl-caption')).toHaveText('Software Engineer II · Platform · L3 · Manager Rahul Nair');

    await expect(page.locator('.pl-alert').first()).toContainText('Overloaded:');

    const kpis = page.getByRole('group', { name: 'Live sprint' });

    await expect(kpis.locator('.pl-stat')).toHaveCount(5);

    for (const name of ['Tasks assigned', 'No update > 2 days', 'Work assigned', 'Utilization', 'Performance index']) {
      await expect(kpis).toContainText(name);
    }

    const attention = card(page, 'Needs attention');

    await expect(attention.locator('thead th')).toHaveText(['Key', 'Summary', 'Status', 'Remaining', 'Due', 'Last activity', 'Signals']);
    await expect(attention.locator('tbody tr').filter({ hasText: 'PLAT-2271' })).toContainText('Low logged time');

    await attention.locator('tbody tr').filter({ hasText: 'PLAT-2271' }).click();

    // the signal badges explain themselves in their tooltip; the Date & time verification rows are gone
    await expect(drawer(page).locator('.pl-badge').filter({ hasText: /^Low logged time$/ })).toHaveAttribute('title', /Jira worklogs cover/);
    await expect(drawer(page)).not.toContainText('Date & time verification');
    // other people's routine edits, not counted as activity, sit behind the field-edits toggle
    await drawer(page).getByRole('button', { name: /^Show all field edits/ }).click();
    await expect(drawer(page)).toContainText('Not counted as activity');
    await expect(drawer(page).getByRole('button', { name: /^Nudge on/ })).toHaveCount(0);

    await page.keyboard.press('Escape');
    await expect(drawer(page)).toHaveCount(0);

    await expect(card(page, 'Utilization by sprint')).toContainText('Overall');
    await expect(card(page, 'Bugs & support')).toContainText('Open bugs in my code');
    await expectNoHorizontalScroll(page);
  });

  test('a closed sprint shows history and a release shows its card', async ({ page }) => {
    await signIn(page, DEMO.employee);
    await page.goto('/overview');

    await page.getByRole('combobox', { name: 'Period' }).selectOption('s:S42');

    await expect(page.getByRole('heading', { level: 1, name: 'Priya Shah' })).toBeVisible();
    // the Delivery card is gone from the Overview
    await expect(card(page, 'Delivery · Sprint 42')).toHaveCount(0);
    await expect(page.locator('main')).not.toContainText('Median cycle time');
    // a single sprint would list only itself, so the sprint breakdown is for months and releases
    await expect(card(page, 'Sprints in Sprint 42')).toHaveCount(0);

    await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Release' }).click();
    await page.getByRole('combobox', { name: 'Period' }).selectOption('r:8.3');

    await expect(card(page, 'NMS 8.3 · release 8.3')).toContainText('Share of release');
    await expect(card(page, 'Sprints in Release 8.3')).toContainText('Sprint 43');
  });
});

test.describe('Work items', () => {
  test('Priya filters the stale issues, searches and opens one', async ({ page }) => {
    await signIn(page, DEMO.employee);
    await page.goto('/work-items');

    await expect(h1(page, 'Priya Shah')).toBeVisible();
    await expect(page.getByRole('group', { name: 'Live sprint' }).locator('.pl-stat')).toHaveCount(4);

    const list = card(page, 'Sprint 43');

    await expect(list.getByRole('tab', { name: /^All/ })).toContainText('8');

    await list.getByRole('tab', { name: /^Stale \/ not started/ }).click();
    await expect(list.locator('tbody tr')).toHaveCount(2);

    await list.getByRole('searchbox', { name: 'Search key or summary' }).fill('snmp');
    await expect(list.locator('tbody tr')).toHaveCount(1);
    await expect(list.locator('tbody tr')).toContainText('PLAT-2217');

    await list.locator('tbody tr').click();
    await expect(drawer(page)).toContainText('SNMP trap parser');
    await page.keyboard.press('Escape');

    await expect(card(page, 'Daily load').locator('li')).not.toHaveCount(0);
    await expectNoHorizontalScroll(page);
  });

  test('Rahul picks Sara and nudges her about a stale issue', async ({ page }) => {
    // Sara, not Priya: other tests count Priya's unread notifications, and a nudge adds one
    sql("DELETE FROM nudges WHERE issue_id IN (SELECT id FROM issues WHERE key = 'PLAT-2247')");
    sql("DELETE FROM notifications WHERE kind = 'work.stale_nudge' AND user_id = (SELECT id FROM users WHERE email = 'sara@pulse.demo')");

    await signIn(page, DEMO.manager);
    await page.goto('/work-items');

    await page.getByRole('combobox', { name: 'Person' }).selectOption({ label: 'Sara Khan' });
    await expect(h1(page, 'Sara Khan')).toBeVisible();

    const list = card(page, 'Sprint 43');

    await list.getByRole('searchbox', { name: 'Search key or summary' }).fill('PLAT-2247');
    await expect(list.locator('tbody tr')).toHaveCount(1);
    await list.locator('tbody tr').click();

    const nudge = drawer(page).getByRole('button', { name: 'Nudge on Slack' });

    await expect(nudge).toBeEnabled();
    await nudge.click();

    await expect(toast(page, 'Slack DM sent to Sara Khan about PLAT-2247')).toBeVisible();
    await expect(drawer(page).getByRole('button', { name: 'Nudge on Slack' })).toBeDisabled();
    await expect(drawer(page)).toContainText('You nudged this issue recently.');
  });
});

test.describe('Period type', () => {
  test.beforeEach(async ({ context }) => {
    await distinctIp(context);
  });

  test('no releases (Jira versions not used): no Release button on Overview, Work items and Team utilization', async ({ page }) => {
    await page.route(/\/api\/v1\/periods$/, async (route) => {
      const res = await route.fetch();
      const body = await res.json();

      await route.fulfill({ response: res, json: { ...body, releases: [] } });
    });

    await signIn(page, DEMO.manager);

    for (const path of ['/overview', '/work-items', '/team-utilization']) {
      await page.goto(path);

      const kinds = page.getByRole('group', { name: 'Period type' });

      await expect(kinds.getByRole('button', { name: 'Sprint' })).toBeVisible();
      await expect(kinds.getByRole('button', { name: 'Month' })).toBeVisible();
      await expect(kinds.getByRole('button', { name: 'Release' })).toHaveCount(0);
    }
  });
});

test.describe('Issue drawer activity', () => {
  test.beforeEach(async ({ context }) => {
    await distinctIp(context);
  });

  test('meaningful events by default; routine field edits behind a toggle, same-minute repeats folded', async ({ page }) => {
    const ev = (id, at, kind, field, summary) => ({ id, occurredAt: at, kind, field, summary, actorName: 'Person A', isBot: false, counted: false });

    await page.route(/\/api\/v1\/work\/issues\/PLAT-2217$/, async (route) => {
      const res = await route.fetch();
      const body = await res.json();

      body.timeline = [
        ev('e1', '2026-09-25T10:39:30Z', 'field_change', 'Fix Version', 'Field “Fix Version” edited'),
        ev('e2', '2026-09-25T10:39:10Z', 'field_change', 'Fix Version', 'Field “Fix Version” edited'),
        ev('e3', '2026-09-25T09:00:00Z', 'field_change', 'labels', 'Field “labels” edited'),
        ev('e4', '2026-09-24T09:00:00Z', 'field_change', 'End Time (Dev)', 'Field “End Time (Dev)” edited'),
        ev('e5', '2026-09-23T09:00:00Z', 'transition', 'status', 'Status → In Progress'),
        ev('e6', '2026-09-22T09:00:00Z', 'comment', null, 'Comment'),
        ev('e7', '2026-09-21T09:00:00Z', 'sprint_change', 'Sprint', 'Moved to Sprint 43'),
        ev('e8', '2026-09-20T09:00:00Z', 'assignee_change', 'assignee', 'Assigned to Person A'),
        ev('e9', '2026-09-19T09:00:00Z', 'commit', null, 'Commit a1b2c3'),
      ];

      await route.fulfill({ response: res, json: body });
    });

    await signIn(page, DEMO.employee);
    await page.goto('/work-items?issue=PLAT-2217');

    const activity = drawer(page).locator('section[aria-labelledby="activity-title"]');
    const rows = activity.locator('ul.timeline > li');
    const toggle = activity.getByRole('button', { name: /field edits/ });

    await expect(toggle).toHaveText('Show all field edits (4)');
    await expect(rows).toHaveCount(5);

    for (const text of ['End Time (Dev)', 'Status → In Progress', 'Comment', 'Assigned to Person A', 'Commit a1b2c3']) {
      await expect(rows.filter({ hasText: text })).toHaveCount(1);
    }

    await expect(activity).not.toContainText('Fix Version');

    await toggle.click();
    await expect(toggle).toHaveText('Hide field edits');
    await expect(rows).toHaveCount(8);
    await expect(rows.filter({ hasText: 'Field “Fix Version” edited (×2)' })).toHaveCount(1);
    await expect(rows.filter({ hasText: 'labels' })).toHaveCount(1);
    await expect(rows.filter({ hasText: 'Moved to Sprint 43' })).toHaveCount(1);
  });
});

test.describe('Overview of a period frozen before units', () => {
  test.beforeEach(async ({ context }) => {
    await distinctIp(context);
  });

  test('a closed sprint snapshot with no unit and nothing committed reads in issues, not "Story points 0 / 0"', async ({ page }) => {
    await page.route(/\/api\/v1\/work\/people\/[^/]+\/overview\?period=s%3AS42|\/overview\?period=s:S42/, async (route) => {
      const res = await route.fetch();
      const body = await res.json();

      // what a sprint frozen by an older build holds: no unit, nothing committed
      body.metrics = { ...body.metrics, com: 0, dsp: 0, commit: { notApplicable: true } };
      delete body.metrics.unit;

      await route.fulfill({ response: res, json: body });
    });

    await signIn(page, DEMO.employee);
    await page.goto('/overview');
    await page.getByRole('combobox', { name: 'Period' }).selectOption('s:S42');

    // the issue layout: On-time delivery and Issues done, never the empty story-point tile
    await expect(page.locator('main')).toContainText('On-time delivery');
    await expect(page.locator('main')).toContainText('Issues done');
    await expect(page.locator('main')).not.toContainText('Story points');
  });
});
