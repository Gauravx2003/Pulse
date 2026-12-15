import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, pickPerson, signInViaApi } from './helpers.js';

/**
 * Task 19.2: Culture values screens (spec culture/culture-values) against the real backend (demo seed,
 * today pinned to 28 Sep 2026, Q3 2026 live). priya@ reads her values, the calculation detail, Moral &
 * Ethics, Discipline and the rules table; rahul@ overrides Priya's Discipline and reverts it, and gives
 * kudos that land in her evidence log.
 */
const KUDOS = 'E2E culture: paired on the sync bug all afternoon';

const h1 = (page) => page.getByRole('heading', { level: 1, name: 'Culture values' });
const card = (page, name) =>
  page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });
const value = (page, name) => page.locator('.pl-value-row', { hasText: name }).first();

async function open(page, who, query = '') {
  await signInViaApi(page, who);
  await page.goto(`/culture${query}`);
  await expect(h1(page)).toBeVisible();
}

const cleanUp = () => {
  sql(`DELETE FROM discipline_overrides o USING people p WHERE p.id = o.person_id AND p.name = 'Priya Shah'`);
  sql(`DELETE FROM kudos WHERE message = '${KUDOS}'`);
};

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test.describe('Culture values as priya@', () => {
  test('values, radar, calculation detail with anchors, and the rules table', async ({ page }) => {
    await open(page, DEMO.employee);

    await expect(page.getByRole('img', { name: /Culture values: Priya vs Team average/ })).toBeVisible();
    await expect(page.locator('.pl-value-row')).toHaveCount(11);

    // the culture pillar beside the team-average legend and as a badge on the values, with the weights on hover
    await expect(page.locator('.legend .pillar-line')).toHaveText(/^Culture pillar · \d\.\d{2} \/ 5$/);
    const badge = page.locator('.pillar-badge');
    await expect(badge).toHaveText(/^Culture pillar \d\.\d{2} \/ 5$/);
    await expect(badge).toHaveAttribute('title', /^Weighted average of 11 values\nOutcome Ownership: \d\.\d{2} × 15%/);
    expect(await badge.textContent()).toContain(((await page.locator('.legend .pillar-line b').textContent()) ?? '').trim());

    await value(page, 'Decision Making').click();
    const calc = card(page, 'How Decision Making is calculated');
    await expect(calc.getByRole('group', { name: 'Score formula' })).toContainText('360° rating');
    // change culture-values-real-stack: Decision Making is measured from Jira and TFS only
    const params = calc.getByRole('table', { name: 'Data parameters' });
    await expect(params.getByRole('row', { name: /Blocker & clarification resolution time/ })).toContainText('Jira · quarter');
    await expect(params.getByRole('row', { name: /PR review turnaround time/ })).toContainText('TFS · last month');
    await expect(params.getByRole('row', { name: /Scope & estimate stability/ })).toContainText('Jira changelog · last 3 sprints');
    await expect(params.getByRole('row', { name: /Decisions documented/ })).toHaveCount(0);
    await expect(calc).not.toContainText('Reported input');
    // Which groups show depends on the last published cycle (the reviews suite publishes Q3), so check there is one.
    await expect(calc.getByRole('table', { name: 'Rater groups' }).getByRole('row').nth(1)).toBeVisible();
    await expect(page.locator('.cv-anchors li.is-current')).toHaveCount(1);
    await expect(card(page, 'Evidence log')).toBeVisible();

    await value(page, 'Moral & Ethics').click();
    await expect(card(page, 'How Moral & Ethics is calculated')).toContainText('360° only');

    const rules = card(page, 'Calculation rules for all 11 values');
    await expect(rules.getByRole('row')).toHaveCount(12);
    await rules.getByRole('row', { name: /Problem Solving/ }).click();
    await expect(card(page, 'How Problem Solving is calculated')).toBeVisible();
  });

  test('Discipline shows rules a–h without the override control; Q2 has no live scores; phone width', async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await open(page, DEMO.employee, '?value=Discipline');

    const discipline = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Discipline · / }) });
    await expect(discipline.getByRole('table', { name: 'Discipline rules a–h' })).toBeVisible();
    await expect(discipline.getByRole('button', { name: 'Override score' })).toHaveCount(0);
    await expectNoHorizontalScroll(page);

    await page.getByLabel('Period').selectOption({ label: 'Q2 2026' });
    await expect(page.getByText('No culture scores for Q2 2026')).toBeVisible();
  });
});

test.describe.serial('Culture values as rahul@', () => {
  test.beforeAll(cleanUp);
  test.afterAll(cleanUp);

  test('overrides Priya’s Discipline with a reason and returns to the automatic score', async ({ page }) => {
    await open(page, DEMO.manager, '?value=Discipline');
    await pickPerson(page, 'Priya Shah');

    const discipline = page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name: /^Discipline · / }) });
    await discipline.getByRole('button', { name: 'Override score' }).click();

    const dialog = page.getByRole('dialog', { name: /Override Discipline score/ });
    await dialog.getByLabel(/^Score/).selectOption('4.25');
    await dialog.getByLabel(/^Reason/).fill('Ran the release rota for the whole sprint');
    await dialog.getByRole('button', { name: 'Save override' }).click();

    await expect(page.getByText('Discipline override saved')).toBeVisible();
    await expect(discipline).toContainText('Manager override to 4.25');
    await expect(value(page, 'Discipline')).toContainText('4.3');

    await discipline.getByRole('button', { name: 'Use auto score' }).click();
    await page.getByRole('dialog', { name: 'Use the automatic score?' }).getByRole('button', { name: 'Use auto score' }).click();
    await expect(page.getByText('Discipline uses the automatic score again')).toBeVisible();
    await expect(discipline).not.toContainText('Manager override');
  });

  test('gives Priya kudos that appear in her evidence log', async ({ page }) => {
    await open(page, DEMO.manager, '?value=Collaboration');
    await pickPerson(page, 'Priya Shah');

    await card(page, 'Evidence log').getByRole('button', { name: 'Give kudos' }).click();
    const dialog = page.getByRole('dialog', { name: 'Give kudos' });
    await dialog.getByLabel(/^To/).selectOption({ label: 'Priya Shah' });
    await dialog.getByLabel(/^What did they do/).fill(KUDOS);
    await dialog.getByRole('button', { name: 'Give kudos' }).click();
    await expect(page.getByText('Kudos given')).toBeVisible();

    // Kudos carry the database time; place this one inside the pinned quarter and reload.
    sql(`UPDATE kudos SET given_at = '2026-09-27T10:00:00+05:30' WHERE message = '${KUDOS}'`);
    await page.reload();
    await expect(card(page, 'Evidence log')).toContainText(KUDOS);
  });
});

// change risk-appetite-rm-confirmation: S241's pending candidates of Sara (a POC) and Priya (an early blocker)
test.describe('Risk Appetite candidates', () => {
  const resetSara = () =>
    sql(`UPDATE extra_items SET state = 'pending', decided_by = NULL, decided_at = NULL, version = version + 1
         WHERE kind = 'risk' AND ref = 'PLAT-2392'`);

  test('rahul@ confirms Sara’s POC from Culture values → Risk Appetite and the parameter counts it', async ({ page }) => {
    resetSara();

    try {
      await open(page, DEMO.manager, '?value=Risk%20Appetite');
      await pickPerson(page, 'Sara Khan');

      const pending = card(page, 'Pending Risk Appetite candidates');
      const row = pending.locator('[data-candidate="PLAT-2392"]');

      await expect(row).toContainText('POC / spike');
      await expect(row).toContainText('counts in “POCs, spikes & R&D tasks delivered”');

      const pocs = card(page, 'How Risk Appetite is calculated').getByRole('row', { name: /POCs, spikes & R&D tasks delivered/ });

      await expect(pocs).toContainText('left out');
      await expect(pocs).toContainText('manager-confirmed');

      await row.getByRole('button', { name: 'Confirm PLAT-2392' }).click();
      await expect(page.getByText('Confirmed PLAT-2392: counts in Risk Appetite')).toBeVisible();
      await expect(row).toHaveCount(0);
      await expect(pocs).not.toContainText('left out');
      await expect(pocs.locator('.pl-badge')).toContainText('/ 5');
    } finally {
      resetSara();
    }
  });

  test('priya@ sees her own candidate awaiting the manager, without Confirm or Reject', async ({ page }) => {
    await open(page, DEMO.employee, '?value=Risk%20Appetite');

    const row = card(page, 'Pending Risk Appetite candidates').locator('[data-candidate="PLAT-2391"]');

    await expect(row).toContainText('Raised early');
    await expect(row).toContainText('Awaiting manager');
    await expect(row.getByRole('button')).toHaveCount(0);
  });
});

test('without a 360° this quarter the values show as a labelled data-only preview', async ({ page }) => {
  // the server's answer for a person with no 360° rating (CultureRoutesTest checks the server side): real numbers,
  // turned into the data-only shape
  await page.route(/\/api\/v1\/culture\/people\/[^/]+\?/, async (route) => {
    const res = await route.fetch();
    const body = await res.json();

    body.scored = false;
    body.dataOnly = true;
    body.pillar = null;
    body.values = body.values.map((v) =>
      v.value === 'Moral & Ethics' ? { ...v, score: null, parts: null } : { ...v, parts: { dataOnly: true, dataScore: v.score, weight: 100 } },
    );

    await route.fulfill({ response: res, json: body });
  });

  await page.route(/\/api\/v1\/culture\/people\/[^/]+\/values\/[^/?]+/, async (route) => {
    const res = await route.fetch();
    const body = await res.json();

    if (body.detail) {
      body.detail = { ...body.detail, parts: { dataOnly: true, dataScore: body.detail.score, weight: 100 }, raterGroups: [], bonusItems: [] };
    }

    await route.fulfill({ response: res, json: body });
  });

  await open(page, DEMO.employee, '?value=Outcome%20Ownership');

  await expect(page.locator('.pl-alert')).toContainText('these scores come from Jira data alone');
  await expect(page.getByText('From Jira data only · click a value to open it')).toBeVisible();
  await expect(page.getByText(/^Culture pillar/)).toHaveCount(0);
  // the same weighted average, labelled a preview, with Moral & Ethics (no score) left out
  await expect(page.locator('.pillar-badge')).toHaveText(/^Data-only average \d\.\d{2} \/ 5$/);
  await expect(page.locator('.pillar-badge')).toHaveAttribute('title', /left out: Moral & Ethics\..*re-normalised.*\nPreview only/s);

  const how = card(page, 'How Outcome Ownership is calculated');

  await expect(how).toContainText('Data-only score');
  await expect(how).toContainText('not used in the performance index or appraisal');
  await expect(how).not.toContainText('360° rating —');
  await expect(how.getByRole('table', { name: 'Data parameters' }).locator('tbody tr')).not.toHaveCount(0);

  await expectNoHorizontalScroll(page);
});

test('the culture pillar re-normalises the weights over the values that have a score', async ({ page }) => {
  // fixed scores and weights: every value 4.0 but Moral & Ethics 2.0 and Discipline with no score yet
  const WEIGHTS = [15, 10, 10, 10, 5, 5, 10, 10, 5, 10, 10];

  await page.route(/\/api\/v1\/culture\/rules/, async (route) => {
    const res = await route.fetch();
    const body = await res.json();

    body.values = body.values.map((v, i) => ({ ...v, weight: WEIGHTS[i] }));
    await route.fulfill({ response: res, json: body });
  });

  await page.route(/\/api\/v1\/culture\/people\/[^/]+\?/, async (route) => {
    const res = await route.fetch();
    const body = await res.json();

    body.scored = true;
    body.dataOnly = false;
    body.values = body.values.map((v) => ({
      ...v,
      score: v.value === 'Discipline' ? null : v.value === 'Moral & Ethics' ? 2 : 4,
      parts: null,
    }));
    await route.fulfill({ response: res, json: body });
  });

  await open(page, DEMO.employee);

  // (4 × 80 + 2 × 10) ÷ 90 = 3.78: Discipline's 10% is left out and the other 90% re-normalised
  await expect(page.locator('.legend .pillar-line')).toHaveText('Culture pillar · 3.78 / 5');

  const badge = page.locator('.pillar-badge');

  await expect(badge).toHaveText('Culture pillar 3.78 / 5');
  await expect(badge).toHaveAttribute('title', /^Weighted average of 10 values\nOutcome Ownership: 4\.00 × 15% \(→ 16\.7%\)/);
  await expect(badge).toHaveAttribute('title', /Moral & Ethics: 2\.00 × 10% \(→ 11\.1%\)/);
  await expect(badge).toHaveAttribute('title', /left out: Discipline\. The other weights \(90%\) are re-normalised to 100%\.$/);
  await expect(value(page, 'Discipline')).toContainText('Not enough input');
});
