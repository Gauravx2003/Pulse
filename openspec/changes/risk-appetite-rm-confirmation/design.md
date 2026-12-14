# Design

## Context

See proposal.md for why. What exists today:

- The three Risk Appetite parameters are filled by `WorkCultureFormulas` (`work.cultureInputs`). `spikes` and `risks`/`blockers` come from the `JIRA_COUNTS` SQL, with the `risk` label as `JiraCulture.RISK_LABEL`. `refactor_perf_prs` comes from `PrStandard.refactorPerf` over the person's quarter PRs. All three use the `ZERO_NA` policy, so a raw value of 0 is already shown as not applicable and its weight is re-normalized. When every data parameter of a value is not applicable, the value falls back to the 360° rating.
- The manager review flow already exists for extra-mile work. `work.extraDetected` (`EffortFormulas.detected`) finds candidates. The `effort.detect-extra` job (`ExtraDetection`) saves the kinds in `SAVED_KINDS` as pending `extra_items` rows, idempotent on `detection_key`. `POST /effort/items/:id/confirm|reject` (permission `effort.confirm`, no self-confirmation, optimistic `version`) decides them. `Effort.CREDITS` maps a kind to the values it credits, and points come from the `pts` rule per kind.
- Action Center items can carry in-place actions (`ActionItems.item(..., actions)`, rendered as extra buttons, handled by `openAction` in `ActionCenterView.vue`), as Jira hygiene does for Mark legit / Keep flagged.
- `RuleCatalogue.withDefaults` fills keys a stored rule version lacks, so a new `pts` key reads its default on existing databases.
- The first End Time (Dev) of an issue is `issue_slippage.original_dev_end`. Jira changelog items other than status, assignee, sprint and worklog are stored as `issue_events` of kind `field_change`, with `field` set to the Jira field name.

## Goals / Non-Goals

**Goals:**
- A single source of truth for Risk Appetite: confirmed `extra_items` rows. Culture scoring and the extra-mile bonus both read them.
- Reuse the existing detection job, confirm endpoints, permission and audit. No new endpoint.

**Non-Goals:**
- Backfilling past quarters. The job works on the current quarter, as it does for the other saved kinds. Frozen quarters keep their snapshot.
- Changing how Risk Appetite is weighted, its bands, or its parameter weights (45 / 30 / 25).
- Notifications for new candidates beyond the Action Center item.

## Decisions

### 1. One new kind `risk` with a `signal` column

Migration `V288` (work module) does three things:
- adds `risk` to the `extra_items.kind` CHECK;
- adds `signal text NULL CHECK (signal IN ('blocker', 'poc', 'refactor'))`;
- adds `CHECK ((kind = 'risk') = (signal IS NOT NULL))`.

The detection key is `risk:<signal>:<ref>:<person>`, so one issue can be both a POC candidate and an early-blocker candidate without colliding.

*Alternative:* three kinds (`riskblocker`, `poc`, `refactor`). Rejected because the rule asks for one configurable point value ("Confirmed early risk / POC · 1.0 pt"), and three kinds would need three `pts` keys and three credit entries. *Alternative:* encode the signal only in `detection_key`. Rejected because the culture query would have to parse keys with `LIKE`.

### 2. Detection, in `EffortFormulas.detected`

All candidates are `is_done = true`, `hours = 0` (they earn points, not time), `requested_by = "Self-initiated"`, and credit `[Risk Appetite]`.

- **blocker:** an `issue_events` row on an issue whose current assignee is the person, by the person (`actor_id`, not a bot), in the period, that is either
  - a `transition` into a status matching block or wait (the same match the current `blockers` count uses), or
  - a `field_change` whose field is `Link` (case-insensitive) and whose `to_value` contains `is blocked by`.

  The event day must be before the first End Time (Dev) (`issue_slippage.original_dev_end`), or before `due_on` when there is no End Time (Dev). With neither date, the event does not count. One candidate per issue (the first such event): ref is the issue key and `occurred_on` is the event day.

  We use the *first* End Time (Dev) so that pushing the date later does not turn a late flag into an early one.
- **poc:** an own issue resolved Done in the period whose type is in `JiraCulture.SPIKE_TYPES`, or whose summary matches `\bPOC\b` or `\bR&D\b` (case-insensitive), or that has a POC label (`JiraCulture.POC_LABEL`). The label rule is kept because an earlier audit found the company labels POCs instead of using the Spike type, and the manager confirms each one anyway. `occurred_on` is the resolved day.
- **refactor:** an own TFS pull request, `Completed`, merged in the period, with the whole word `refactor` or `perf`/`performance` in its *title*. Linked Jira labels are no longer read, as the request asks for the title only. `occurred_on` is the merged day.

`Effort.RISK = "risk"` is added to `ExtraDetection.SAVED_KINDS`, and `Effort.CREDITS` gets `RISK → [Risk Appetite]`. `ExtraItemRepository.saveDetected` writes `signal`. It keeps its rule that a confirmed or rejected row is never changed.

`JiraCulture.RISK_LABEL` is deleted.

### 3. Culture inputs read confirmed items only

`WorkCultureFormulas` loses `spikes`, `risks` and `blockers` from `JIRA_COUNTS`, and the refactor/perf part of `prInputs`. It gains one query:

```
SELECT signal, count(*) FROM extra_items
WHERE person_id = $1 AND kind = 'risk' AND state = 'confirmed' AND occurred_on BETWEEN $2 AND $3
GROUP BY signal
```

This sets `spikes_pocs_delivered = poc`, `early_risks_raised = blocker` and `refactor_perf_prs = refactor`, each 0 when absent. `ZERO_NA` then makes 0 not applicable. `refactor_perf_prs` leaves `TFS_KEYS`, because it no longer depends on PR data being present.

`EffortFormulas.EXTRA_ITEMS` is already a topic of `work.cultureInputs`, so a confirm or reject invalidates the culture inputs straight away.

*Alternative:* keep auto-counting and only add the review. Rejected by the request, since unverified signals must not move scores.

### 4. Rule `pts.risk`

- `RuleCatalogue` default `pts.risk = 1`, field `f("pts.risk", "Confirmed early risk / POC", "Points per item", NUMBER, 0, 3, 0.5, "")` in the effort and extra-mile group.
- The S100 seed is not edited: applied seeds are checksum-locked, so editing it would stop existing databases from starting. Fresh and existing databases read the default through `withDefaults`.
- `RulesView.vue` gets the field mapping.
- Existing databases read the default through `withDefaults`. A task checks that this works for a nested `pts` key.

The parameter descriptions in `CultureParameters` are rewritten to say "confirmed by the manager" and to drop the label.

### 5. Action Center: one item per candidate, with in-place actions

A new provider key, `effort.risk-candidates` (in `EffortActionProvider.all()`), is shown to holders of `effort.confirm`. It gives one Medium item per pending `risk` row of the user's reports: `"<signal label>: <ref> · <title>"`, with button Open in Jira, or Open PR for a refactor / perf PR. The button opens the issue or the TFS pull request in a new tab: the provider puts its link (`issues.html_url`, else `pull_requests.url` for a `PR …` ref) in `target.url`, and `openItem` opens `target.url` instead of a screen. Only a candidate whose ref is not synced keeps the button Open (target effort, person). Its actions are:
- `{id: 'confirm', label: '✓ Confirm', item, version}`
- `{id: 'reject', label: '✕ Reject', item, version}`

`TO_CONFIRM` adds `AND kind <> 'risk'`, so these candidates are not counted twice. In `ActionCenterView.vue`, `openAction` handles `confirm` and `reject`: it posts to `/effort/items/:item/<id>` with `{version}`, removes the item, and shows a toast. A 409 version conflict shows the error and reloads.

### 6. Risk Appetite value detail

`ValueDetail.vue` adds a "Pending Risk Appetite candidates" card when the value is Risk Appetite. It shows rows from `GET /effort/people/:id?period=<quarter>` filtered to `kind = 'risk' && state = 'pending'`: signal, ref, title, detection note, date, and Open in Jira (Open PR for a refactor / perf PR), which opens the item's `url` in a new tab for every viewer. The effort item row (`EffortFormulas` `ITEM_ROW`) takes `url` from the issue, and for a `risk` item with a `PR …` ref from the pull request.
- Confirm and Reject show when the viewer has `effort.confirm` and is not the person. Otherwise the rows show "Awaiting manager".
- After a decision, the culture detail and the list reload.
- The effort person endpoint already accepts a quarter period (`q:2026-Q3`, answered as `q:Q3`), so the card asks for the culture quarter directly. No backend change is needed (task 5.1).

### 7. Effort presentation

`frontend/src/modules/effort/presentation.js` gets `risk: { label: 'Early risk / POC', tone: 'accent' }`, plus signal sub-labels (Raised early, POC / spike, Refactor / perf PR) shown in the item title and the evidence modal.

## Risks / Trade-offs

- [Scores drop until managers review] Everyone's Risk Appetite data signal becomes not applicable until candidates are confirmed, so scores move to the 360° rating. → This is the intended behaviour (marked BREAKING in the proposal). The Action Center item makes the backlog visible.
- [Blocker-link field name unverified] The changelog field for links may not be `Link` on the live Jira. → A verification task checks `SELECT DISTINCT field FROM issue_events WHERE kind = 'field_change'` on `pulse_live`. If links are not in the changelog, only status moves count and the design is updated.
- [Candidate volume] The POC label and summary rules may raise many candidates for some people. → Each one is one click to reject, and a rejected candidate never comes back.
- [Same issue in two signals] One issue can be a POC and an early blocker, and with both confirmed it counts in both parameters. → Accepted: they are different behaviours, and the manager confirms each.

## Migration Plan

1. Deploy `V288`. It is additive: a new nullable column and wider CHECKs.
2. The next `effort.detect-extra` run saves pending candidates for the current quarter.
3. Rollback: delete `kind = 'risk'` rows, then revert the code. The column and CHECKs can stay.
