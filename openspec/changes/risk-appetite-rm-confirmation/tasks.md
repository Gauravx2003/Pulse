    # Tasks

## 1. Data model and rule

- [x] 1.1 Add migration `backend/modules/work/migrations/V288__extra_items_risk.sql`: `risk` in the `extra_items.kind` CHECK, nullable `signal` column with CHECK `IN ('blocker','poc','refactor')`, and CHECK `(kind = 'risk') = (signal IS NOT NULL)` (design §1). Verify: a clean test DB migrates. Inserting a `risk` row without a signal, or a `midsprint` row with one, fails.
- [x] 1.2 Add `Effort.RISK`, `Effort.CREDITS` `risk → [Risk Appetite]`, the `pts.risk = 1` default and the field "Confirmed early risk / POC" in `RuleCatalogue` (effort & extra-mile group) (design §4). Applied seeds are checksum-locked, so `S100` is not edited: existing and fresh databases read `pts.risk` through `withDefaults`. Verify: `RuleCatalogueTest` and `EffortTest` cover the default and `Effort.points` of a done `risk` item (1.0). A rule version without `pts.risk` reads 1 through `withDefaults` (new test case).
- [x] 1.3 The Rules page draws `pts.risk` from the rule catalogue, so `RulesView.vue` needs no mapping (it is not hidden as an unused-module rule). Add the `risk` kind with its signal sub-labels to `frontend/src/modules/effort/presentation.js` (design §4, §7). Verify: the Rules page shows "Confirmed early risk / POC · 1.0" under Monthly effort & extra-mile points, and saving 1.5 is read back.

## 2. Detection and saving

- [x] 2.1 In `EffortFormulas.detected`, detect the three Risk Appetite signals: blocker (status move to Blocked/Waiting or an "is blocked by" `Link` change by the assignee before the first End Time (Dev), else before the due date), poc (Spike/POC/R&D type, POC or R&D in the summary, or a POC label, resolved in the period), and refactor (merged PR with refactor/perf in the title). Detection key is `risk:<signal>:<ref>:<person>` (design §2). Verify: `EffortFormulasTest` cases for every scenario of "Risk Appetite candidate detection": blocked early, link early, raised too late, blocked by someone else, spike, summary POC, refactor PR, and a `risk` label alone giving nothing.
- [x] 2.2 Delete `JiraCulture.RISK_LABEL` and every use of it. Verify: `grep -rn RISK_LABEL backend` finds nothing and the project compiles.
- [x] 2.3 Add `risk` to `ExtraDetection.SAVED_KINDS` and write `signal` in `ExtraItemRepository.saveDetected` through the repository's `SqlExecutor` (Vert.x standards: parameterized Tuple, no blocking). Verify: `ExtraDetectionTest` runs the job twice and gets one pending row per candidate. A rejected candidate stays rejected after a rerun.

## 3. Culture scoring

- [x] 3.1 In `WorkCultureFormulas`, drop `spikes`, `risks` and `blockers` from `JIRA_COUNTS` and the refactor/perf part of `prInputs`. Fill the three Risk Appetite inputs from confirmed `risk` items grouped by signal, and take `refactor_perf_prs` out of `TFS_KEYS` (design §3). Verify: `WorkCultureInputsTest` shows pending and rejected items not counting, a confirmed item counting 1 in its own parameter, and only pending items giving all three inputs as not applicable. Replace the old "risk label and early blocker" assertion.
- [x] 3.2 Rewrite the three Risk Appetite descriptions in `CultureParameters` (no `risk` label, "confirmed by the manager"). Verify: `CultureScoreTest` / `CultureDetailTest` show a person with no confirmed candidates scored from 360° + bonus for Risk Appetite. `grep -rn "label “risk”\|labelled “risk”" backend/calc` finds nothing.
- [x] 3.3 Check that a confirm or reject invalidates `work.cultureInputs` (topic `EffortFormulas.EXTRA_ITEMS`). Verify: `EffortCultureTest` confirms a `risk` item and reads a Risk Appetite score that has moved, with no cache wait.

## 4. Action Center

- [x] 4.1 Add provider key `effort.risk-candidates` to `EffortActionProvider`: one Medium item per pending `risk` row of the user's reports, for holders of `effort.confirm` only, with in-place actions `confirm` / `reject` carrying the item id and version. Exclude `kind = 'risk'` from `TO_CONFIRM` (design §5). Verify: `ActionCenterRoutesTest` (it runs the real providers on the seed; `ActionCenterServiceTest` only uses stub providers) shows the separate item with its actions and the "waiting for your confirmation" count without risk items. Users without `effort.confirm` (Employee, Peer) get 403 on the whole Action Center (existing role-matrix test), and the provider returns nothing for them, the same check `TO_CONFIRM` uses.
- [x] 4.2 Handle the `confirm` / `reject` actions in `ActionCenterView.vue`: post to `/effort/items/:id/confirm|reject` with `{version}`, take the item out of Do today, toast, and reload on a 409. Verify: `e2e/action-center.spec.js` confirms one seeded candidate and rejects another in place, and both leave Do today.

## 5. Culture values UI

- [x] 5.1 Check that `GET /effort/people/:id` accepts a quarter period (`q:2026-Q4`). If it does not, decide between months-of-quarter on the client and quarter support in `EffortService`, and record the choice in design §6. Verify: `EffortRoutesTest` case for the chosen form.
- [x] 5.2 Add a "Pending Risk Appetite candidates" card to `ValueDetail.vue` for Risk Appetite: signal, ref, title, note, date. Confirm/Reject show only for a viewer with `effort.confirm` who is not the person; otherwise the rows read "Awaiting manager". After a decision, the detail reloads (design §6). Verify: `e2e/culture.spec.js` covers a manager confirming from Culture values → Risk Appetite (the parameter table count rises), and an employee seeing no buttons.

## 6. Demo data

- [x] 6.1 Applied seeds are checksum-locked, so add new seed files instead of editing `S120` / `S240`: one that changes the "Jira label “risk”" source labels of the seeded culture signals to "Confirmed early risks · Q3", and one demo seed (`S241`) with 4 pending `risk` rows (one per signal, two POCs) for seeded reports of the demo manager. None is confirmed, so the seeded scores stay equal to the prototype (`CoreSeedOracleTest`); confirming is shown in the UI. Verify: a fresh seed shows the pending rows in Effort, Action Center and Risk Appetite, and the backend seed tests stay green.

## 7. Integration checks

- [x] 7.1 Run the full backend test suite, then `npm run lint` and `npm run build` in `frontend/`. Verify: all green, no DB test skipped.
- [x] 7.2 On `pulse_live`, run `SELECT DISTINCT field FROM issue_events WHERE kind = 'field_change'` to confirm the link field name. Then run `effort.detect-extra` once and check the candidates in Culture values → Risk Appetite and Action center. Verify: candidates appear as pending for real people, no person's Risk Appetite counts an unconfirmed item, and design §2 is updated if the link field differs.

- [x] 7.3 After the screen check: the Risk Appetite candidate's button opens its Jira issue (Open in Jira) or TFS pull request (Open PR) in a new tab, in the Action Center (instead of going to Effort) and in Culture values → Risk Appetite (design §5, §6). Verify: `ActionCenterRoutesTest` shows the Jira and PR links in `target.url` with their labels, and Open with no link for an unsynced ref. `npm run lint` and `npm run build` pass.

## Workflow follow-up

- Archive the change after review and merge (`/openspec-archive-change risk-appetite-rm-confirmation`).
