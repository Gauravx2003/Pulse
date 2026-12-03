import { expect, test } from '@playwright/test';
import { sql } from './db.js';
import { DEMO, distinctIp, signIn } from './helpers.js';

/**
 * The bell keeps itself up to date (shell/notifications.js): GET /notifications every 30 s while the tab is
 * visible, none while it is hidden, and at once when the tab becomes visible or the window gets focus again.
 * The page clock is installed so 30 s pass without waiting; the notification itself is a real row.
 */
const TEXT = 'E2E polling: a notification sent while the tab was away';

/** Sets the page's visibility and fires visibilitychange, as switching tabs does. */
async function setVisibility(page, state) {
  await page.evaluate((s) => {
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => s });
    document.dispatchEvent(new Event('visibilitychange'));
  }, state);
}

test.beforeEach(async ({ context }) => {
  await distinctIp(context);
  sql(`DELETE FROM notifications WHERE text = '${TEXT}'`);
});

test.afterEach(() => {
  sql(`DELETE FROM notifications WHERE text = '${TEXT}'`);
});

test('polls every 30 s while visible, not while hidden, and at once on returning to the tab', async ({ page }) => {
  const calls = [];

  page.on('request', (r) => {
    if (/\/api\/v1\/notifications(\?|$)/.test(r.url())) {
      calls.push(Date.now());
    }
  });

  await page.clock.install();
  await signIn(page, DEMO.employee);

  const bell = page.getByRole('button', { name: /^Notifications/ });

  await expect(bell).toBeVisible();
  await expect.poll(() => calls.length).toBeGreaterThan(0);

  // visible: one more read after 30 s
  let before = calls.length;

  await page.clock.runFor(30_000);
  await expect.poll(() => calls.length).toBeGreaterThan(before);

  // hidden: 30 s pass without a read
  await setVisibility(page, 'hidden');
  before = calls.length;
  await page.clock.runFor(31_000);
  await page.waitForTimeout(300);
  expect(calls.length).toBe(before);

  // a notification arrives while the tab is away; coming back shows it at once, without waiting for the tick
  sql(`INSERT INTO notifications (user_id, kind, text, link) SELECT id, 'work.stale_nudge', '${TEXT}', '/work-items'
       FROM users WHERE email = 'priya@pulse.demo'`);

  await page.clock.runFor(3_000);
  await setVisibility(page, 'visible');
  await expect.poll(() => calls.length).toBeGreaterThan(before);

  await bell.click();
  await expect(page.getByRole('dialog', { name: 'Notifications' })).toContainText(TEXT);
});

test('signing out stops the polling', async ({ page }) => {
  const calls = [];

  page.on('request', (r) => {
    if (/\/api\/v1\/notifications(\?|$)/.test(r.url())) {
      calls.push(Date.now());
    }
  });

  await page.clock.install();
  await signIn(page, DEMO.employee);
  await expect.poll(() => calls.length).toBeGreaterThan(0);

  await page.getByRole('button', { name: 'Sign out' }).first().click();
  await expect(page.getByRole('button', { name: /^Notifications/ })).toHaveCount(0);

  const before = calls.length;

  await page.clock.runFor(65_000);
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.waitForTimeout(300);
  expect(calls.length).toBe(before);
});
