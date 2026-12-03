# Design

## Context

See proposal.md for the motivation.

**Where things live today:**
- `calc/core/CultureParameters` (Track 1) holds the 35 parameter definitions as code: key, name, source label, how it is measured, bands, direction, weight, unit, zero rule and display format.
- `CultureScore.parameter` scores one parameter. It picks the band from the raw value and marks it not applicable when the raw value is null, or when it is 0 and the definition says `zeroIsNoOpportunity`. Parameters with format `signal` read `culture_signals` instead of inputs.
- The inputs come from two ports. `work.cultureInputs` (`calc/work/WorkCultureFormulas`, Track 2) and `people.cultureInputs` (`calc/people/CultureInputsFormulas`, Track 3) each return `{key: {raw, of?, high?}}`.

**Data Pulse already holds:**
- **Jira:** issues with `issue_type`, `status_name`, `waiting`, sprints and the changelog (`issue_events`: transitions, field changes with field id, comments, sprint changes). Bugs and support tickets come from live Jira (V390, with severity and `PROD` from the label). Extra-mile items are detected from the changelog.
- **No labels or components on issues.** The mapper reads labels only to mark PROD bugs, and reads no components.
- **PRs:** only the demo seed has PRs (`PrFormulas`). There is no TFS or GitHub connector.
- **Pulse:** `one_on_one_actions (due_on, done)`, kudos, visits with CSAT and escalation type, attendance, training ratings, weekly pulse, and `extra_items` with kind and confirmation.

## Goals / Non-Goals

**Goals:**
- Every parameter is measured or explicitly "Source not connected". Nothing is self-reported.
- Live data works today with Jira and Pulse only. TFS parameters switch on when a TFS source exists, with no formula change.
- The demo stays complete and stable, so the oracle tests can be updated once.

**Non-Goals:**
- Building a TFS connector. It is a separate change that would take the place of the on-hold GitHub tasks 26.4–26.6.
- Making bands or parameter weights editable in Rules & thresholds.
- Changing the value weights, the data share `s`, the 360° rater weights or the extra-mile bonus caps.
- Changing Discipline rules a and c–i, apart from the wording of b and g.

## Decisions

### 1. Definitions stay in `CultureParameters`, keyed by stable ids

- Parameters that carry on keep their key, so snapshots and history stay comparable: `commitment_met`, `issues_carried_over`, `customer_visit_rating`, `bugs_fixed_without_reopening`, `others_bugs_fixed_proactively`, `support_tickets_resolved`, `mid_sprint_work_absorbed`, `areas_worked_in`, `training_rating`, `median_cycle_time`, `stale_share`, `median_pr_size`, `logged_vs_estimate`, `pr_reviews_given`, `review_comments_standard`, `office_presence`, `delivery_overloaded_sprints` and `mood_heavy_weeks`.
- Their name, source label, how-text, bands or weight may change.
- New parameters get new keys.
- The `signal` format and `CultureParameters.signalKeys()` are removed, because no parameter reads `culture_signals` any more.
- *Alternative:* keep `signal` for the demo. Rejected: the spec now forbids seeded signals.

### 2. The parameter table

Notation:
- **Bands** are the cut-offs for scores 5 / 4 / 3 / 2. Anything worse than the last cut-off scores 1.
- **↑** means higher is better. **↓** means lower is better.
- **Zero** says what a raw 0 does: **NA** is no opportunity (the parameter is left out), **1** scores 1, and **—** means 0 is scored normally by the bands.
- **Track** is who measures it. **State** says whether the measurement is **kept**, **changed** or **new**.

| Value | Key | Name | Source · window | Measure | Bands | Dir | W | Zero | Track | State |
|---|---|---|---|---|---|---|---|---|---|---|
| OO | `commitment_met` | Sprint commitment met | Jira · last 3 sprints | done ÷ committed, avg of 3 finished sprints | 95/85/70/55 % | ↑ | 40 | — | 2 | kept |
| OO | `issues_carried_over` | Low carry-over rate | Jira · last 3 sprints | issues carried over per sprint (avg) | 0/1/2/4 | ↓ | 25 | — | 2 | changed (per sprint, was total) |
| OO | `clean_pr_builds` | Clean PR builds (zero own breaks) | TFS · quarter | PRs with no build/test failure caused by own commits ÷ PRs | 98/92/85/75 % | ↑ | 15 | NA if 0 PRs | 2 | new |
| OO | `one_on_one_actions_overdue` | 1:1 action items closed on time | Pulse 1:1s · quarter | own actions past `due_on` and not done, or done after due | 0/1/2/3 | ↓ | 10 | NA if no 1:1s | 3 | new |
| OO | `customer_visit_rating` | Customer visit CSAT | Pulse Visits · quarter | average CSAT | 4.8/4.3/3.8/3.0 | ↑ | 10 | NA if no visits | 3 | kept |
| DM | `blocker_resolution_days` | Blocker & clarification resolution time | Jira · quarter | median working days of own issues' Blocked/Waiting stints (PhaseDwell `blocked`) | 1/2/3/4 d | ↓ | 40 | NA if none | 2 | new |
| DM | `pr_review_turnaround_hours` | PR review turnaround time | TFS · last month | median hours from review request to own first decision (approve / reject / wait) | 4/12/24/48 h | ↓ | 35 | NA if no reviews | 2 | new |
| DM | `scope_estimate_churn` | Scope & estimate stability | Jira changelog · last 3 sprints | own sprint issues whose estimate, story points or due date changed after sprint start ÷ own sprint issues | 10/20/35/50 % | ↓ | 25 | — | 2 | new |
| PS | `bugs_fixed_without_reopening` | Bugs fixed without reopening | Jira Bugs · quarter | unchanged | 98/92/85/75 % | ↑ | 40 | NA if none fixed | 2 | kept |
| PS | `others_bugs_fixed_proactively` | Self-picked bug fixes | Jira Bugs · quarter | unassigned bugs picked up and resolved | 3/2/1/0 | ↑ | 30 | **1** | 2 | changed (zero rule) |
| PS | `support_tickets_resolved` | Support tickets resolved | Jira `Type = Support` · quarter | unchanged | 4/3/2/1 | ↑ | 30 | NA | 2 | kept |
| RA | `spikes_pocs_delivered` | POCs, spikes & R&D tasks delivered | Jira · quarter | own Done issues of type Spike / POC / R&D, or with a POC label (`poc`, `poc-*`, `*-poc`) | 3/2/1/0 | ↑ | 45 | NA | 2 | new (was signal) |
| RA | `early_risks_raised` | Early risks & blockers raised | Jira · quarter | issues created or labelled `risk` by the person, plus moves to Blocked made before the issue's due date or End Time (Dev) | 4/3/2/1 | ↑ | 30 | NA | 2 | new (was signal) |
| RA | `refactor_perf_prs` | Core refactoring / perf PRs | TFS · quarter | merged PRs whose title type is `refactor` or `perf` | 3/2/1/0 | ↑ | 25 | NA | 2 | new |
| Ad | `mid_sprint_work_absorbed` | Mid-sprint work absorbed | Jira changelog · quarter | done `midsprint` + `takeover` extra-mile items | 4/3/2/1 | ↑ | 40 | NA | 2 | changed (adds takeovers) |
| Ad | `areas_worked_in` | Breadth across components & repos | Jira + TFS · 6 months | distinct Jira components of own Done issues ∪ TFS repos with own merged PRs | 4/3/2/1 | ↑ | 35 | — | 2 | changed (components + repos) |
| Ad | `training_rating` | Training plan rating | Pulse Training · quarter | unchanged | 4.5/3.75/3.0/2.25 | ↑ | 25 | NA if no plan | 3 | kept |
| AiE | `median_cycle_time` | Median cycle time | Jira · last 3 sprints | In Progress → In QA or Done, working days, median | 2/3/4.5/6 d | ↓ | 35 | — | 2 | changed (In QA ends it) |
| AiE | `stale_share` | Low stale share of open work | Jira · active sprint | stale ÷ open, both without Waiting and In QA | 0/15/30/50 % | ↓ | 25 | — | 2 | changed (denominator) |
| AiE | `median_pr_size` | Small, focused PRs | TFS · last month | median changed lines | 200/300/400/600 | ↓ | 20 | NA | 2 | kept |
| AiE | `logged_vs_estimate` | Effort predictability | Jira · last 3 sprints | (logged + work-interval hours) ÷ original estimate on done issues | 110/125/140/160 % | ↓ | 20 | NA if no estimates | 2 | changed (interval hours) |
| Col | `pr_reviews_given` | PR reviews given | TFS · last month | PRs of others reviewed | 15/10/6/3 | ↑ | 25 | NA if TFS not connected | 2 | kept |
| Col | `review_comments_standard` | Review comment quality | TFS · last month | standard comments ÷ comments | 85/70/55/40 % | ↑ | 20 | NA | 2 | kept |
| Col | `helped_others` | Helped others & issue takeovers | Jira + TFS · quarter | commits or reviews on peers' issues + `help` + `takeover` items | 4/3/2/1 | ↑ | 20 | NA | 2 | changed (no mentees, new bands) |
| Col | `cross_component_and_kudos` | Cross-component work & kudos | Jira + Pulse · quarter | own Done issues outside the person's main component + in-app kudos received | 4/3/2/1 | ↑ | 20 | NA | 2 + 3 | new (replaces `kudos_received`, `cross_team_issues`) |
| Col | `office_presence` | Office & on-site presence | Attendance + Visits · quarter | unchanged | 95/85/70/55 % | ↑ | 15 | NA if no upload | 3 | kept |
| Res | `delivery_overloaded_sprints` | Delivery in overloaded sprints | Jira · last 6 sprints | unchanged | 90/80/65/50 % | ↑ | 40 | NA if none | 2 | kept |
| Res | `prod_escapes_handled` | PROD escapes & customer escalations handled | Jira + Visits · quarter | resolved PROD bugs + resolved urgent (High) support tickets + reported Escalation visits | 3/2/1/0 | ↑ | 35 | NA | 3 | new (replaces `incidents_handled`) |
| Res | `mood_heavy_weeks` | Mood in heavy weeks | Weekly pulse · 6 weeks | unchanged | 4.0/3.5/3.0/2.5 | ↑ | 25 | NA | 2 | kept |
| Rsf | `automation_prs` | Internal tools, scripts & automation PRs | TFS · quarter | merged PRs with no work item, or `chore`/`build`/`ci` type, + confirmed `untracked` items | 3/2/1/0 | ↑ | 40 | NA | 2 | changed (was `useful_tools_scripts`) |
| Rsf | `tests_templates_ci` | Reusable templates & test coverage | TFS + Jira · quarter | merged PRs of type `test` or touching test, template or CI paths, + Done Jira issues with a label containing `template` or `automat` (not `miss`) | 4/3/2/1 | ↑ | 35 | NA | 2 | new |
| Rsf | `confirmed_extra_mile_impact` | Confirmed extra-mile impact | Pulse Effort · quarter | manager-confirmed `untracked` and `proactivefix` items | 3/2/1/0 | ↑ | 25 | NA | 3 | new |

Weights per value:
- OO 40+25+15+10+10
- DM 40+35+25
- PS 40+30+30
- RA 45+30+25
- Ad 40+35+25
- AiE 35+25+20+20
- Col 25+20+20+20+15
- Res 40+35+25
- Rsf 40+35+25

Each set totals 100. A unit test asserts this.

### 3. Zero rule

`zeroIsNoOpportunity` stays. A new flag, `zeroScoresOne`, makes a raw 0 score 1, which only "Self-picked bug fixes" uses. Without the flag, a last cut-off of 0 would give band 2 at 0.

*Alternative:* change the bands to 3/2/1/0.5. Rejected: the bands table would show a cut-off nobody chose.

### 4. "Source not connected"

The parameter result gets `sourceMissing: true` when the input carries `{raw: null, note: "source"}`. The UI shows "Source not connected" instead of "—".

- **TFS inputs** are null while there are no PR rows for the person and no PR source is connected.
- **Demo:** the seeded PRs feed the TFS parameters, with the source label "TFS". Seed PR rows that lack the new fields (build result, first decision time, type) get them in the seed.

### 5. New stored data

- **Track 2 migration:** `issues.labels text[]` and `issues.components text[]`.
- **Track 3:** `JiraMapper` writes `labels` and `components`. The mapping version is bumped so the next sync is a full read that back-fills them.
- **Issue types and labels:** Spike, POC and R&D are recognised by issue type name, ignoring case, and POC work also by its label (`poc`, `poc-*`, `*-poc`), because the company labels POCs (task 1.3). Reusable work is a label containing `template` or `automat`, not `miss`. The rules sit in `JiraCulture`.
- **PR fields** for the TFS parameters need no new column (task 1.2): `pull_requests` already holds `build_passed`, `repo`, `title` and `work_item_key`, and `pr_reviews.reviewed_at` gives each reviewer's decision time.
  - `work.prStats` adds `builds {judged, clean}` (a failed build counts as an own break), `turnaround` (median hours from the PR opening to the person's review decision), `kinds` (merged PRs by title type, parsed from `WORKITEM type(scope): summary`), `repos` (repositories of merged PRs) and `noWorkItem`.
  - In the demo seed each reviewer decides after the PR's seeded first-review hours, then 2 hours apart. Before, every review was seeded at 11:00.

### 6. Discipline

- **Rule b** already reads the live sprint's stale list, and `Workload.stalable` excludes In QA and Waiting. Only the spec and the panel text change. A test pins the behaviour.
- **Rule g** already uses the person's PR standard this month (`prDiscReview`). The source label becomes TFS. While there are no PRs, the review part is left out instead of falling back to the stored value on live data. The demo keeps its stored value.

### 7. Kudos

- Kudos count only inside `cross_component_and_kudos`, as part of one parameter's count, the same way the old `kudos_received` counted.
- The spec line "evidence, not score" stays true for the 360° part.
- Slack `/kudos` ingestion has no code today, so only the spec changes.

## Risks / Trade-offs

- **Demo culture scores move for every value but Moral & Ethics.**
  → Update the oracle expectations once, in the Track 1 task. Closed-quarter snapshots stay frozen.
- **On live data, the TFS weight is spread over Jira parameters**, so a value can rest on one or two parameters.
  → The parameter table shows "Source not connected" and the remaining weights, so the manager sees the coverage.
- **Labels and components may be used unevenly in the real Jira.**
  → Before Track 2 finalises `early_risks_raised`, `areas_worked_in` and `cross_component_and_kudos`, run a read-only count on `pulse_live` of issues with labels and components. With no data, the parameter is not applicable rather than wrong.
- **Spike/POC issue type names may differ in the real Jira.**
  → Read the type names from `pulse_live` and put them in the constant.
- **Removing the `signal` format breaks tests that read `culture_signals`.**
  → Remove or rewrite those tests in the same Track 1 task.

- **`pulse_live` counts (task 1.3, 3 Dec 2026, after a full sync with mapping version 14; anonymized):**
  - 10,761 Jira issues. 10,727 have at least one label, and 10,736 have a component (44 distinct components). 13 of the 14 linked people finished an issue with a component in the last 6 months, so breadth and cross-component work have data.
  - **No issue has the label `risk`.** "Early risks & blockers raised" therefore counts only early moves to Blocked or Waiting until the team starts labelling risks: 1,166 such moves on 917 issues.
  - **No issue type is Spike, POC or R&D.** POC work is labelled instead: `POC` or `poc` on about 190 issues, plus variants such as `dev-poc` and `POC-Failed`. With the type-only rule, "POCs, spikes & R&D tasks delivered" is not applicable for everyone.
  - 142 issues carry exactly `template` or `automation` (any case). About 300 more carry variants such as `Monitor-Template` or `Automation-Testing`.
  - Labels also hold sizes (`Small(S)`) and people's names, so a label rule must match named labels, never "any label".

## Migration Plan

1. **Track 2:** the labels and components migration, and the PR fields in the seed.
2. **Track 3:** the mapper writes labels and components (a full re-sync), and the people inputs.
3. **Track 1:** new `CultureParameters`, the zero rule and source-missing handling in `CultureScore`, removal of `signal`, the oracle update.
4. **Track 3:** UI copy.

Seeds are forward-only, so S120 (generated, already applied everywhere) is not edited: the culture module's demo seed `S372__demo_retire_culture_signals.sql` deletes the seeded signals instead.

Steps 1 and 2 can land before step 3 without any visible change. **Rollback:** revert step 3. The extra columns are harmless.

## Open Questions

- **Main component.** Which component counts as a person's "main component" for `cross_component_and_kudos`? The default is the component of most of the person's Done issues in the last 6 months. This can be tuned after the `pulse_live` count.
- **Urgent support ticket.** Is an "urgent support ticket" severity High, or a separate Jira priority? The default is High severity (Blocker, Critical, Highest, High).
