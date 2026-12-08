import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, expectNoHorizontalScroll, signInViaApi } from './helpers.js';

/**
 * Task 21.3: Training screens (spec growth/training-mentoring) against the real backend (demo seed, today
 * pinned to 28 Sep 2026). One plan goes through its whole lifecycle across three people:
 * rahul@ assigns "Code review & PR standard" to Rohit (2 weeks from 7 Sep, so the period has ended),
 * sara@ (mentor) records the assessment and her review, rahul@ writes the manager review and decision,
 * rohit@ signs off. rohit@ also submits this week's check-in on his onboarding plan.
 */
const ROHIT = 'rohit@pulse.demo';
const SARA = 'sara@pulse.demo';
const PLAN = 'Code review & PR standard';

const h1 = (page, name) => page.getByRole('heading', { level: 1, name });
const card = (page, name) =>
  page.locator('section.pl-card').filter({ has: page.getByRole('heading', { level: 2, name, exact: true }) });

async function open(page, who, tab) {
  await signInViaApi(page, who);
  await page.goto(tab ? `/training?tab=${tab}` : '/training');
  await expect(h1(page, 'Training plans')).toBeVisible();
}

async function fillDialog(page, values) {
  const dialog = page.getByRole('dialog');

  for (const [label, value] of Object.entries(values)) {
    // a required field's label ends in "*"
    const escaped = label.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const field = dialog.getByLabel(new RegExp(`^${escaped}\\*?$`));
    const tag = await field.evaluate((el) => el.tagName.toLowerCase());

    if (tag === 'select') {
      // pick the option whose text contains the value
      const option = field.locator('option', { hasText: value }).first();
      await field.selectOption(await option.getAttribute('value'));
    } else {
      await field.fill(value);
    }
  }

  return dialog;
}

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
});

test.describe.serial('Training lifecycle', { tag: '@flow' }, () => {
  // This suite's own notices would change other suites' unread counts; only its kinds, as suites run in parallel.
  let notificationsSince = '';

  test.beforeAll(() => {
    notificationsSince = sql('SELECT now()::text');
  });

  test.afterAll(() => {
    sql(`DELETE FROM notifications WHERE created_at >= '${notificationsSince}' AND (kind LIKE 'training.%' OR kind LIKE 'mentoring.%')`);
  });

  test.beforeAll(() => {
    // Start clean: Rohit's earlier run of this plan and this week's onboarding check-in.
    sql(`DELETE FROM review_requests WHERE cycle_id IN (SELECT id FROM review_cycles WHERE assignment_id IN (
           SELECT a.id FROM training_assignments a JOIN training_plan_versions v ON v.plan_id = a.plan_id AND v.plan_version = a.plan_version
           JOIN people p ON p.id = a.person_id JOIN users u ON u.id = p.user_id WHERE u.email = '${ROHIT}' AND v.name = '${PLAN}'))`);
    sql(`DELETE FROM training_assignments a USING training_plan_versions v, people p, users u
         WHERE v.plan_id = a.plan_id AND v.plan_version = a.plan_version AND p.id = a.person_id AND u.id = p.user_id
           AND u.email = '${ROHIT}' AND v.name = '${PLAN}'`);
    sql(`DELETE FROM training_checkins c USING training_assignments a, people p, users u
         WHERE a.id = c.assignment_id AND p.id = a.person_id AND u.id = p.user_id AND u.email = '${ROHIT}' AND c.period_start = '2026-09-28'`);
  });

  test('rahul@ assigns the plan from Trainees & assignments', async ({ page }) => {
    await open(page, DEMO.manager, 'trainees');

    await expect(page.getByRole('tab', { name: 'Trainees & assignments' })).toHaveAttribute('aria-selected', 'true');
    await expect(card(page, 'Mentors')).toContainText('Sara Khan');

    await page.getByRole('button', { name: 'Assign plan' }).click();
    const dialog = await fillDialog(page, { Person: 'Rohit Kulkarni', Plan: PLAN, Mentor: 'Sara Khan', 'Start date': '2026-09-07' });
    await dialog.getByRole('button', { name: 'Assign' }).click();

    await expect(page.getByText('1 plan assigned')).toBeVisible();
    await expect(card(page, 'Trainees & assignments')).toContainText(PLAN);
  });

  test('rohit@ submits this week’s check-in on his onboarding plan', async ({ page }) => {
    await open(page, ROHIT);

    await page.getByRole('tab', { name: /Software Engineer onboarding/ }).click();
    const checkins = card(page, 'Weekly check-ins');
    await checkins.getByRole('button', { name: 'Submit' }).first().click();

    const dialog = await fillDialog(page, { 'What you did': 'Fixed my first bug and paired on code review.', 'Hours spent': '20' });
    await dialog.getByRole('button', { name: 'Submit check-in' }).click();

    await expect(page.getByText('Check-in submitted')).toBeVisible();
    await expect(checkins).toContainText('Submitted');
  });

  test('sara@ records the assessment and writes the mentor review', async ({ page }) => {
    await open(page, SARA, 'mentor');

    const pending = card(page, 'Pending for you');
    await pending.getByRole('row', { name: /Assessment to take.*Rohit Kulkarni/ }).click();

    await page.getByRole('button', { name: 'Record assessment' }).click();
    let dialog = await fillDialog(page, { Date: '2026-09-25', 'Score %': '85', Notes: 'Reviewed five PRs to the standard with clear reasons.' });
    await dialog.getByRole('button', { name: 'Record assessment' }).click();
    await expect(page.getByText('Assessment recorded')).toBeVisible();

    await page.getByRole('button', { name: 'Write mentor review' }).click();
    dialog = await fillDialog(page, {
      'Rating (1–5)': '4',
      'What went well': 'Clear, labelled review comments.',
      'What to improve': 'Ask for context before suggesting rewrites.',
    });
    await dialog.getByRole('button', { name: 'Save review' }).click();
    await expect(page.getByText('Final review saved')).toBeVisible();
  });

  test('rahul@ writes the manager review and decides Completed', async ({ page }) => {
    await open(page, DEMO.manager, 'trainees');

    await card(page, 'Trainees & assignments').getByRole('row', { name: new RegExp(`Rohit Kulkarni.*${PLAN}`) }).click();
    await page.getByRole('button', { name: 'Write manager review & decision' }).click();

    const dialog = await fillDialog(page, {
      'Rating (1–5)': '4',
      'What went well': 'Review quality improved quickly.',
      'What to improve': 'Keep PRs small.',
      Decision: 'Completed',
    });
    await dialog.getByRole('button', { name: 'Save review' }).click();
    await expect(page.getByText('Final review saved')).toBeVisible();
  });

  test('rohit@ signs off and the plan is completed', async ({ page }) => {
    await open(page, ROHIT);

    await page.getByRole('tab', { name: new RegExp(PLAN) }).click();
    await page.getByRole('button', { name: 'Review & sign off feedback' }).click();

    const dialog = await fillDialog(page, { 'Rate the plan (1–5)': '5', 'Rate your mentor (1–5)': '5' });
    await dialog.getByRole('button', { name: 'Sign off' }).click();

    await expect(page.getByText('Signed off')).toBeVisible();
    await expect(page.getByRole('tab', { name: new RegExp(PLAN) })).toContainText('Completed');
  });
});

test.describe('Training screens', () => {
  test('Plan library shows pass rate, average outcome and trainee rating', async ({ page }) => {
    await open(page, DEMO.manager, 'library');

    const library = card(page, 'Plan library');
    await expect(library.getByRole('columnheader', { name: 'Pass rate' })).toBeVisible();
    await expect(library.getByRole('columnheader', { name: 'Avg outcome' })).toBeVisible();
    await expect(library.getByRole('columnheader', { name: 'Trainee rating' })).toBeVisible();
    await expect(library).toContainText('Software Engineer onboarding');

    await page.getByRole('button', { name: 'New plan' }).click();
    await expect(page.getByRole('dialog', { name: 'New training plan' })).toBeVisible();
    await page.keyboard.press('Escape');
  });

  test('A plan’s values are picked, checkpoints chosen by day and modules edited as rows', async ({ page }) => {
    const name = `Vertx basics ${Date.now()}`;
    await open(page, DEMO.manager, 'library');

    await page.getByRole('button', { name: 'New plan' }).click();
    const dialog = page.getByRole('dialog', { name: 'New training plan' });
    await dialog.getByLabel(/^Name\*?$/).fill(name);
    await dialog.getByLabel(/^Weeks\*?$/).fill('3');

    // culture values are checkboxes of the 11; checkpoint days are chips: every week end in one click, or any day
    await dialog.getByRole('checkbox', { name: 'Adaptability' }).check();
    await dialog.getByRole('checkbox', { name: 'Problem Solving' }).check();
    const days = dialog.getByRole('group', { name: 'Checkpoint days picked' });
    await dialog.getByRole('button', { name: 'Add end-of-week checkpoints' }).click();
    await expect(days).toHaveText(/Day 7.*Day 14.*Day 21/);
    await expect(dialog.getByRole('button', { name: 'Add end-of-week checkpoints' })).toBeDisabled();
    await dialog.getByRole('button', { name: 'Remove day 14' }).click();
    await dialog.getByLabel(/another day/).fill('30');
    await dialog.getByRole('button', { name: 'Add day' }).click();
    await expect(dialog).toContainText('A checkpoint is a day within the plan (1 to 21).');
    await dialog.getByLabel(/another day/).fill('10');
    await dialog.getByRole('button', { name: 'Add day' }).click();
    await expect(days.getByRole('button', { name: /^Remove day/ })).toHaveCount(3);
    await expect(days).toHaveText(/^\s*Day 7\s*×\s*Day 10\s*×\s*Day 21\s*×\s*$/);

    // the week choice runs 1 to the plan's weeks
    await dialog.getByRole('button', { name: '+ Add module' }).click();
    await expect(dialog.getByLabel('Module 1 week').locator('option')).toHaveText(['1', '2', '3']);
    await dialog.getByLabel('Module 1 type').selectOption('Course');
    await dialog.getByLabel('Module 1 hours').fill('4');
    await dialog.getByLabel('Module 1 title').fill('Async programming');

    // a row without a title is refused under the Modules field
    await dialog.getByRole('button', { name: '+ Add module' }).click();
    await dialog.getByLabel('Module 2 hours').fill('6');
    await dialog.getByRole('button', { name: 'Create plan' }).click();
    await expect(dialog).toContainText('Every module needs a title.');

    await dialog.getByLabel('Module 2 week').selectOption('3');
    await dialog.getByLabel('Module 2 type').selectOption('Hands-on task');
    await dialog.getByLabel('Module 2 title').fill('Vertx Web REST API');
    await expect(dialog).toContainText('2 modules · 10 h');
    await dialog.getByRole('button', { name: 'Create plan' }).click();
    await expect(dialog).toBeHidden();

    const row = card(page, 'Plan library').getByRole('row').filter({ hasText: name });
    await expect(row).toContainText('3 w · 2 modules · 10 h');
    await expect(row).toContainText('Problem Solving, Adaptability');

    // Edit opens the rows as saved; reordering keeps them
    await row.getByRole('button', { name: 'Edit' }).click();
    const edit = page.getByRole('dialog', { name: `Edit plan · ${name}` });
    await expect(edit.getByLabel('Module 2 title')).toHaveValue('Vertx Web REST API');
    await expect(edit.getByLabel('Module 2 type')).toHaveValue('Hands-on task');
    await expect(edit.getByRole('checkbox', { name: 'Adaptability' })).toBeChecked();
    await expect(edit.getByRole('checkbox', { name: 'Collaboration' })).not.toBeChecked();
    await expect(edit.getByRole('group', { name: 'Checkpoint days picked' }).getByRole('button')).toHaveCount(3);
    await page.keyboard.press('Escape');

    await row.getByRole('button', { name: 'Delete' }).click();
    await page.getByRole('button', { name: 'Delete plan' }).click();
    await expect(row).toHaveCount(0);
  });

  test('Assign asks only for person, plan, mentor, start and meetings, and shows what the plan sets', async ({ page }) => {
    await open(page, DEMO.manager, 'trainees');

    await page.getByRole('button', { name: 'Assign plan' }).click();
    const dialog = page.getByRole('dialog', { name: 'Assign training plan' });

    // the five fields; the cadence and the window wait under "Customize schedule"
    for (const label of [/^Person\*?$/, /^Plan\*?$/, /^Mentor\*?$/, /^Start date\*?$/, /^Mentor meetings$/]) {
      await expect(dialog.getByLabel(label)).toBeVisible();
    }
    await expect(dialog.getByLabel('Check-in cadence')).toBeHidden();
    await expect(dialog.getByLabel('Working days for the assessment')).toHaveCount(0);
    await expect(dialog.getByLabel(/^Mentor\*?$/).locator('option', { hasText: 'Sara Khan' })).toHaveText(/active trainees?$/);

    // Ownership & decision making: 4 weeks, 18 h, weekly check-ins, checkpoints on day 14 and 28
    await dialog.getByLabel(/^Plan\*?$/).selectOption({ label: 'Ownership & decision making · 4 weeks' });
    const plan = dialog.getByRole('group', { name: 'From the plan' });
    await expect(plan).toContainText('4 weeks');
    await expect(plan).toContainText('18 h total · 4.5 h/wk');
    await expect(plan).toContainText('Weekly check-ins');
    await expect(plan).toContainText('Checkpoints day 14, 28');
    await expect(plan).toContainText('Pass mark 70%');
    await expect(plan.locator('.pl-badge')).toHaveCount(0);

    // from Mon 5 Oct the period ends Sun 1 Nov and the assessment is due 3 working days later
    await dialog.getByLabel(/^Start date\*?$/).fill('2026-10-05');
    const dates = dialog.getByRole('group', { name: 'Schedule' });
    await expect(dates).toContainText('Training ends 1 Nov 2026');
    await expect(dates).toContainText('Assessment due 4 Nov 2026 (3 working days after)');

    await dialog.getByText('Customize schedule (optional)').click();
    await expect(dialog.getByLabel('Check-in cadence')).toBeVisible();
    await dialog.getByLabel('Assessment window (working days)').fill('5');
    await expect(dates).toContainText('Assessment due 6 Nov 2026 (5 working days after)');
    await page.keyboard.press('Escape');

    // a plan over the weekly load shows the warning
    const heavy = `Crash course ${Date.now()}`;
    await page.getByRole('tab', { name: 'Plan library' }).click();
    await page.getByRole('button', { name: 'New plan' }).click();
    const create = page.getByRole('dialog', { name: 'New training plan' });
    await create.getByLabel(/^Name\*?$/).fill(heavy);
    await create.getByLabel(/^Weeks\*?$/).fill('1');
    await create.getByRole('button', { name: '+ Add module' }).click();
    await create.getByLabel('Module 1 hours').fill('30');
    await create.getByLabel('Module 1 title').fill('Everything');
    await create.getByRole('button', { name: 'Create plan' }).click();
    await expect(create).toBeHidden();

    await page.getByRole('tab', { name: 'Trainees & assignments' }).click();
    await page.getByRole('button', { name: 'Assign plan' }).click();
    await dialog.getByLabel(/^Plan\*?$/).selectOption({ label: `${heavy} · 1 weeks` });
    await expect(dialog.getByRole('group', { name: 'From the plan' })).toContainText('30 h total · 30 h/wk');
    await expect(dialog.getByRole('group', { name: 'From the plan' })).toContainText('Over 16 h/wk');
    await page.keyboard.press('Escape');

    await page.getByRole('tab', { name: 'Plan library' }).click();
    const row = card(page, 'Plan library').getByRole('row').filter({ hasText: heavy });
    await row.getByRole('button', { name: 'Delete' }).click();
    await page.getByRole('button', { name: 'Delete plan' }).click();
    await expect(row).toHaveCount(0);
  });

  test('Edit assignment changes the cadence and the assessment window later', async ({ page }) => {
    await open(page, DEMO.manager, 'trainees');

    // Kiran's Ownership & decision making runs weekly; the edit is put back at the end
    await card(page, 'Trainees & assignments').getByRole('row').filter({ hasText: 'Kiran Rao' }).first().click();
    await page.getByRole('button', { name: 'Edit assignment' }).click();
    const dialog = page.getByRole('dialog', { name: /^Edit assignment · Kiran Rao/ });
    await expect(dialog.getByLabel('Check-in cadence')).toHaveValue('Weekly');
    await expect(dialog.getByLabel('Assessment window (working days)')).toHaveValue('3');

    await dialog.getByLabel('Check-in cadence').selectOption('Daily');
    await dialog.getByLabel('Assessment window (working days)').fill('5');
    await dialog.getByRole('button', { name: 'Save changes' }).click();
    await expect(page.getByText('Assignment updated')).toBeVisible();
    await expect(card(page, 'Daily check-ins')).toBeVisible();

    await page.getByRole('button', { name: 'Edit assignment' }).click();
    await expect(dialog.getByLabel('Assessment window (working days)')).toHaveValue('5');
    await dialog.getByLabel('Check-in cadence').selectOption('Weekly');
    await dialog.getByLabel('Assessment window (working days)').fill('3');
    await dialog.getByRole('button', { name: 'Save changes' }).click();
    await expect(card(page, 'Weekly check-ins')).toBeVisible();
  });

  test('A mentor sees every mentee and opens their plan with nothing pending', async ({ page }) => {
    await open(page, SARA, 'mentor');

    // Sara mentors Anjali on the Software Engineer onboarding
    const mentees = card(page, 'Your mentees');
    const anjali = mentees.getByRole('row').filter({ hasText: 'Anjali Nair' }).filter({ hasText: 'Software Engineer onboarding' });
    await expect(anjali).toHaveCount(1);

    await anjali.click();
    await expect(card(page, 'Software Engineer onboarding')).toContainText('Anjali Nair');
    await expectNoHorizontalScroll(page);
  });

  test('A trainee’s feedback to acknowledge is waiting for them, and a rating awaits the assessment', async ({ page }) => {
    // Rohit's Jira discipline refresher (daily, 21 Sep – 2 Oct): one reviewed check-in with a comment, not acknowledged
    sql(`UPDATE training_assignments SET acknowledgements = '{}'::jsonb WHERE external_id = 'ta390n'`);
    await open(page, ROHIT);
    await page.getByRole('tab', { name: /Jira discipline refresher/ }).click();

    const tile = (eyebrow) => page.locator('.pl-stat').filter({ has: page.locator('.pl-eyebrow', { hasText: new RegExp(`^${eyebrow}$`) }) });
    const waiting = async () => Number(await tile('Waiting for you').locator('.pl-stat-value').innerText());
    const navBadge = page.getByRole('navigation', { name: 'Main' }).getByLabel(/need action$/);

    const feedback = card(page, 'Feedback');
    await expect(feedback.getByRole('button', { name: 'Acknowledge' })).toHaveCount(1);
    const before = await waiting();
    expect(before).toBeGreaterThanOrEqual(1);
    await expect(tile('Waiting for you')).toContainText('Open the plan');
    await expect(navBadge.first()).toHaveText(String(before));

    // one verified check-in, no assessment or checkpoint: no score yet
    await expect(tile('Training rating')).toContainText('—');
    await expect(tile('Training rating')).toContainText('Provisional');
    await expect(tile('Training rating')).toContainText('awaiting checkpoint/assessment');
    await expect(tile('Training rating')).not.toContainText('/ 5');
    // the check-in tile names every period of the plan: the working days 21 Sep – 2 Oct, the 2 Oct holiday left out
    await expect(tile('Check-ins')).toContainText('9 total');
    await expect(card(page, 'Mentoring sessions')).toContainText(/Mentor Sara Khan · \w+ · \d+ \/ \d+ this week/);

    await feedback.getByRole('button', { name: 'Acknowledge' }).click();
    await page.getByRole('dialog').getByRole('button', { name: 'Acknowledge' }).click();
    await expect(page.getByText('Feedback acknowledged')).toBeVisible();
    await expect.poll(waiting).toBe(before - 1);

    sql(`UPDATE training_assignments SET acknowledgements = '{}'::jsonb WHERE external_id = 'ta390n'`);
  });

  test('A trainee with one plan sees it once, without the plan picker', async ({ page }) => {
    await open(page, 'kiran@pulse.demo');

    await expect(page.getByRole('tablist', { name: 'My training plans' })).toHaveCount(0);
    await expect(card(page, 'Ownership & decision making')).toBeVisible();
  });

  test('A mentor answers a session request from Pending for you, and it closes', async ({ page }) => {
    const note = `Can we go over the on-call runbook? ${Date.now()}`;

    // Rohit asks Priya, his onboarding mentor
    await open(page, ROHIT);
    await page.getByRole('tab', { name: /Software Engineer onboarding/ }).click();
    await page.getByRole('button', { name: 'Ask for a session' }).click();
    await page.getByRole('dialog').getByLabel(/^What would you like to go over\?\*?$/).fill(note);
    await page.getByRole('dialog').getByRole('button', { name: 'Send request' }).click();
    await expect(page.getByText('Request sent to your mentor')).toBeVisible();

    await open(page, 'priya@pulse.demo', 'mentor');
    const pending = card(page, 'Pending for you');
    await pending.getByRole('row').filter({ hasText: 'Session requested' }).filter({ hasText: note }).click();

    // Log session opens with the request as the topic
    const dialog = page.getByRole('dialog', { name: 'Log mentoring session · Rohit Kulkarni' });
    await expect(dialog.getByLabel(/^Topics\*?$/)).toHaveValue(note);
    await dialog.getByLabel(/^Date\*?$/).fill('2026-09-28');
    await dialog.getByRole('button', { name: 'Log session' }).click();
    await expect(page.getByText('Session logged')).toBeVisible();

    await expect(pending.getByRole('row').filter({ hasText: 'Session requested' }).filter({ hasText: 'Rohit Kulkarni' })).toHaveCount(0);
    const sessions = card(page, 'Mentoring sessions');
    await expect(sessions).not.toContainText('Session requested');
    // the mentor sees the meeting cadence and this week's sessions, not their own name
    await expect(sessions).toContainText(/Cadence: \w[\w ]* · [1-9]\d* \/ \d+ this week/);
    await expect(sessions).not.toContainText('Mentor Priya');
  });

  test('An employee without a plan or mentees sees an empty My training', async ({ page }) => {
    await open(page, DEMO.employee);

    await expect(page.getByRole('tab', { name: 'Trainees & assignments' })).toHaveCount(0);
    await expectNoHorizontalScroll(page);
  });
});
