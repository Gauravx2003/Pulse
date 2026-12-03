# Proposal

## Why

Bugs & support was designed around attributing each bug to whoever wrote the code, through a Jira "is caused by" link or `git blame` on the fixing PR. Our team does not work that way. Leads triage bugs, or developers pick them up from the pool, and nobody records a cause. In `pulse_live`, 3 of 1,464 Jira bugs have an "is caused by" link. So "Open bugs in own code", "Bugs fixed for others" and "Disputes to decide" read 0 for everyone, and the open bugs show up as "untraced".

Jira `Support` issues (57 in `pulse_live`) land only in `issues`. `support_tickets` holds demo rows only, so the support queue, support hours and the "Extra support ticket" credit never use live data. The culture values and the Quality pillar also lean on the attribution, so they penalize or skip people for a signal the team never produces.

## What Changes

- **Live Jira Support tickets.** Every `Support` issue that is not a sub-task is also synced into `support_tickets`, keyed by its Jira key, and it stays in `issues` so workload and utilization still count the time.
  - **Customer**: the summary text before the first `|`, ignoring generic prefixes such as "Support" or "Client call".
  - **Priority**: mapped from the Jira priority.
  - **Status**: Open or Resolved.
  - **How taken**: Assigned by whoever gave the ticket to its assignee, from the changelog. A Jira ticket is never self-picked: the customer team tells a developer, who creates or takes it.
  - **Hours**: Jira logged time, falling back to the person's work-interval hours.
  - **CSAT**: left empty.
- **Bug mapping refined (mapping version 12).**
  - A bug closed without a fix (Jira status Aborted, or the resolution Cannot Reproduce, Duplicate, Won't Fix and similar) is Resolved but **not fixed**: it has no fixer and never counts as a resolved bug.
  - **Self-picked**: a bug is self-picked when its fixer moved it from unassigned to themselves, per the changelog. This replaces "proactive = self-assigned on someone else's code".
- **Credit.**
  - A self-picked fix creates a pending **Proactive fix** item (1.5 pts).
  - A resolved support ticket that was self-picked, or that reached the person outside their sprint plan, creates a pending **Extra support ticket** item (1 pt).
  - The same issue never also earns a mid-sprint or take-over item.
- **Waiting rule.** Jira `Waiting` (and the other configured Waiting statuses) never makes a Support or Bug issue Stale. This already holds for all issues; it is now stated and tested for these two types.
- **BREAKING (UI and API): code-owner attribution removed from Bugs & support.**
  - The views no longer show "open bugs in own code", "fixed for others", attribution or disputes.
  - The `dispute`, `disputes/:id/decide` and `take` routes are removed, as is the "Disputed attribution" Action Center trigger.
  - The tables and their history stay; nothing is deleted.
- **Redesigned Team tab.**
  - Four KPIs: Open bugs (unassigned · in production), Self-picked fixes (quarter), Support tickets (hours this period), Support queue.
  - A people table: open bugs assigned, High, bugs resolved, in production, reopened, self-picked, support tickets, support hours.
  - A period table: created, High, in production, resolved, self-picked, tickets, hours.
  - Unassigned open bugs and support tickets for anyone to pick up.
- **Redesigned Person tab.**
  - Four KPIs: open bugs assigned (High), bugs resolved (in production), self-picked fixes, support tickets (hours).
  - Open bugs assigned (with Mark resolved), open bugs to pick up, a period history, support tickets taken (with Resolve) and the support queue (with Take ticket).
- **Culture values.**
  - "Open bugs traced to own code" is always not applicable, and the other Outcome Ownership weights re-normalize.
  - "Bugs fixed without reopening" and "Support tickets resolved" come from the synced bugs and tickets.
  - "Others' bugs fixed proactively" becomes "Self-picked bug fixes", not applicable at zero.
- **Quality pillar (15%), computed from bugs.** It is the average of two scores, each banded 1–5:
  - the person's reopen rate on bugs they fixed in the quarter;
  - the team's production-escape rate for the quarter.

  A person who fixed no bugs gets the team half only. When the team has no synced bugs, the seeded value stays. The bands are editable rules.
- **Backfill.** `bugs` and `support_tickets` are filled from the issues and changelogs already in `pulse_live`. No new Jira read is needed, though the mapping-version bump makes the next sync a full read.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `work/bugs-support`: replaces attribution, dispute and take-over with assignment, the self-picked pool, resolved and escaped bugs and the support queue, using live Jira Bug and Support data and the new Team and Person views.
- `admin/integrations-connectors`: the Jira connector also writes `bugs` (non-fix resolutions, self-picked) and `support_tickets` (customer, how taken, hours).
- `work/effort-extra-mile`: proactive fix means a self-picked bug fix; an extra support ticket means one taken outside the sprint plan; one credit per issue.
- `culture/culture-values`: the bug parameters lose code attribution and read the live bugs and tickets.
- `platform/calculation-engine`: the Quality pillar is computed from bugs (personal reopen rate and team escape rate) and seeded only when there is no bug data.
- `insight/action-center`: the disputed-attribution trigger is removed; the high-severity trigger counts open High bugs assigned to the team.
- `work/work-items`: Support and Bug issues in a Waiting status are never Stale.

## Impact

- **Connector:**
  - `JiraMapper` / `JiraConnector`: the support mapping, non-fix resolutions, self-picked, `resolution` in the fields, and `MAPPING_VERSION` 12.
  - New migration `V392` (work module) adding columns and re-creating the views, plus the backfill.
  - The reserved range in `ConnectorsModule` becomes V393–V399.
- **Bugs module:**
  - `BugRepository`, `BugService` and `BugsRoutes` get the new payloads; the dispute, decide and take routes are removed.
  - `contract.test`, `BugActionProvider`.
- **Calc:**
  - `BugStats` (new counts) and `WorkloadFormulas` (`work.bugStats` and `work.bugHistory`).
  - `EffortFormulas` (detections and dedupe), `WorkCultureFormulas` / `CultureParameters`.
  - `CoreFormulas` / `PerformanceIndex` (Quality), `RuleCatalogue` (quality bands).
- **Frontend:** `BugsView.vue` is rewritten; `DisputeModal.vue` is deleted.
- **Tests:**
  - New: connector mapping tests and `LiveBugsTest` / `LiveSupportTest`.
  - Updated: demo oracle tests (Track 2 seed, Effort, culture), whose bug and support figures change by design.
- **Docs:** `docs/live-connectors.md`.
- **Out of scope:**
  - Showing the performance index for live people, who still have no seeded Delivery, OKR or Growth.
  - Including the Jira `Defect` type.
  - TFS / CI attribution.
