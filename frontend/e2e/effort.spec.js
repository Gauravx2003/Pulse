import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signIn } from './helpers.js';

/**
 * Task 11.3: the Effort screens against the real backend (demo seed, today pinned to 28 Sep 2026),
 * following reference 7.4 "Screen detail — Effort": the Team tab for rahul@ (KPIs, people, requesters,
 * review with Confirm and Reject, Confirm all), the evidence modal, and the Person tab for priya@
 * (planning signal, KPIs, where the time went, daily log, items, culture updates). The items a test
 * decides are set back to pending first, so repeated runs pass.
 */
const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) => page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const toast = (page, text) => page.getByRole('status').filter({ hasText: text });
const period = (page) => page.getByRole('combobox', { name: 'Period' });

async function chooseMonth(page, key) {
  await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Month' }).click();
  await period(page).selectOption(key);
}

function pending(ref) {
  sql(`UPDATE extra_items SET state = 'pending', decided_by = NULL, decided_at = NULL WHERE ref = '${ref}'`);
}

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test('Rahul reviews the team: KPIs, people, requesters and the items to confirm', async ({ page }) => {
  pending('SUP-8831');
  pending('SUP-8845');

  await signIn(page, DEMO.manager);
  await page.goto('/effort');
  await chooseMonth(page, 'm:2026-09');

  await expect(h1(page, 'Effort · Platform team')).toBeVisible();
  await expect(page.getByRole('group', { name: 'Team effort' }).locator('.pl-stat')).toHaveCount(4);

  const people = card(page, 'People · Sep 2026');

  await expect(people.locator('tbody tr')).toHaveCount(8);

  // a header sorts the people: numbers largest first, a second click reverses
  const hoursHeader = people.locator('th').filter({ hasText: 'Hours' });
  const hoursOf = async () => (await people.locator('tbody tr td:nth-child(2)').allInnerTexts()).map((t) => parseFloat(t) || 0);

  await hoursHeader.getByRole('button').click();
  await expect(hoursHeader).toHaveAttribute('aria-sort', 'descending');
  const down = await hoursOf();
  expect(down).toEqual([...down].sort((a, b) => b - a));

  await hoursHeader.getByRole('button').click();
  await expect(hoursHeader).toHaveAttribute('aria-sort', 'ascending');
  const up = await hoursOf();
  expect(up).toEqual([...up].sort((a, b) => a - b));

  await expect(card(page, 'Who gives unplanned work').locator('li')).not.toHaveCount(0);

  const review = card(page, 'Review extra-mile points');

  await expect(review.getByRole('button', { name: 'Confirm all done items' })).toBeEnabled();

  await review.getByRole('button', { name: 'Confirm SUP-8831' }).click();
  await expect(toast(page, 'Confirmed: +1 pts → Collaboration')).toBeVisible();
  await expect(review.getByRole('button', { name: 'Confirm SUP-8831' })).toHaveCount(0);

  await review.getByRole('button', { name: 'Reject SUP-8845' }).click();
  await expect(toast(page, 'Not counted')).toBeVisible();

  await review.locator('li').filter({ hasText: 'SUP-8822' }).getByRole('button').first().click();

  const modal = page.getByRole('dialog');

  await expect(modal).toContainText('How it was detected');
  await expect(modal).toContainText('Culture values credited');
  await modal.getByRole('button', { name: 'Close', exact: true }).last().click();

  await expectNoHorizontalScroll(page);

  await people.locator('tbody tr').filter({ hasText: 'Priya Shah' }).click();
  await expect(h1(page, 'Priya Shah')).toBeVisible();
  await expect(page.getByRole('tab', { name: 'Person' })).toHaveAttribute('aria-selected', 'true');
});

test('the evidence modal opens a synced issue in Jira, and has no link without one', async ({ page }) => {
  // the demo issues have no Jira URL: one item gets one, as a synced issue's html_url
  await page.route(/\/api\/v1\/effort\/team(\?|$)/, async (route) => {
    const res = await route.fetch();
    const json = await res.json();

    json.review = (json.review ?? []).map((i) => ({ ...i, url: i.ref === 'SUP-8822' ? 'https://jira.example.local/browse/SUP-8822' : null }));
    await route.fulfill({ response: res, json });
  });

  await signIn(page, DEMO.manager);
  await page.goto('/effort');
  await chooseMonth(page, 'm:2026-09');

  const review = card(page, 'Review extra-mile points');
  const modal = page.getByRole('dialog');

  await review.locator('li').filter({ hasText: 'SUP-8822' }).getByRole('button').first().click();

  const link = modal.locator('[data-test="evidence-jira"]');

  await expect(link).toHaveText(/Open in Jira/);
  await expect(link).toHaveAttribute('href', 'https://jira.example.local/browse/SUP-8822');
  await expect(link).toHaveAttribute('target', '_blank');
  await modal.getByRole('button', { name: 'Close', exact: true }).last().click();

  await review.locator('li').filter({ hasNotText: 'SUP-8822' }).first().getByRole('button').first().click();
  await expect(modal).toContainText('How it was detected');
  await expect(modal.locator('[data-test="evidence-jira"]')).toHaveCount(0);
});

test('a month lists the Jira issues behind its unplanned hours when there are no extra items', async ({ page }) => {
  // anonymized: a month without extra items whose unplanned hours are the fallback's (bugs created in the month)
  await page.route(/\/api\/v1\/effort\/people\/[^/?]+(\?|$)/, async (route) => {
    const res = await route.fetch();
    const json = await res.json();

    json.effort = {
      ...json.effort,
      items: [],
      unplanned: 16,
      unplannedFallback: {
        hours: 16,
        reactive: 16,
        takeover: 0,
        issues: [
          { key: 'PROJ-2', reason: 'reactive', hours: 4, issueType: 'Bug', title: 'Export fails on long windows', url: null },
          { key: 'PROJ-1', reason: 'reactive', hours: 12, issueType: 'Bug', title: 'Login loops on expired token', url: 'https://jira.example.local/browse/PROJ-1' },
        ],
      },
    };
    await route.fulfill({ response: res, json });
  });

  await signIn(page, DEMO.employee);
  await page.goto('/effort');
  await chooseMonth(page, 'm:2026-09');

  const unplanned = card(page, 'Unplanned & extra work');
  const fallback = unplanned.locator('[data-test="unplanned-fallback"]');

  await expect(unplanned).not.toContainText('No unplanned or extra work in this period.');
  await expect(fallback.getByRole('heading')).toHaveText('Counted as unplanned · 16 h');
  await expect(fallback).toContainText('Sep 2026 has no single sprint');

  // most hours first, each with why it counts and its hours
  const rows = fallback.locator('[data-test="unplanned-issue"]');

  await expect(rows).toHaveCount(2);
  await expect(rows.nth(0)).toContainText('PROJ-1');
  await expect(rows.nth(0)).toContainText('Login loops on expired token');
  await expect(rows.nth(0)).toContainText('Bug created in Sep 2026');
  await expect(rows.nth(0)).toContainText('12 h');
  await expect(rows.nth(0).getByRole('link', { name: /Open in Jira/ })).toHaveAttribute('href', 'https://jira.example.local/browse/PROJ-1');
  await expect(rows.nth(1).getByRole('link')).toHaveCount(0);
});

test('Priya sees her own effort without the Team tab or confirm buttons', async ({ page }) => {
  await signIn(page, DEMO.employee);
  await page.goto('/effort');
  await chooseMonth(page, 'm:2026-09');

  await expect(h1(page, 'Priya Shah')).toBeVisible();
  await expect(page.getByRole('tab', { name: 'Team' })).toHaveCount(0);

  await expect(page.locator('.pl-alert').filter({ hasText: 'Planning' })).toContainText(
    'This is a planning signal for the manager, not a performance problem.',
  );
  await expect(page.getByRole('group', { name: 'Effort · Sep 2026' }).locator('.pl-stat')).toHaveCount(5);

  await expect(card(page, 'Where the time went')).toContainText('Planned sprint work');

  // untracked PRs and reviews show counts, not 0 h; a non-zero count opens the PRs behind it
  const counts = page.getByRole('list', { name: 'Work with no hours logged' });

  await expect(counts.locator('li[data-kind="untracked"]')).not.toContainText('0 h');
  await expect(counts.locator('li[data-kind="untracked"]').getByRole('button')).toHaveCount(0);
  await expect(counts.locator('li[data-kind="reviews"]')).toContainText(/\d+ reviews/);

  await counts.getByRole('button', { name: /Reviews for others/ }).click();

  const reviews = page.getByRole('dialog', { name: 'Reviews for others · Sep 2026' });

  await expect(reviews.locator('[data-test="pr-list"] li')).not.toHaveCount(0);
  await reviews.getByRole('button', { name: 'Close', exact: true }).last().click();
  await expect(reviews).toHaveCount(0);
  await expect(card(page, 'Daily log · Sep 2026').locator('.day')).toHaveCount(30);

  const items = card(page, 'Unplanned & extra work');

  await expect(items.locator('li')).not.toHaveCount(0);
  await expect(items.getByRole('button', { name: /^Confirm / })).toHaveCount(0);

  await expect(card(page, 'Culture value updates from extra work').locator('tbody tr')).not.toHaveCount(0);

  await page.getByRole('group', { name: 'Period type' }).getByRole('button', { name: 'Sprint' }).click();
  await expect(card(page, 'Sprint by sprint')).toBeVisible();
  await expectNoHorizontalScroll(page);
});
