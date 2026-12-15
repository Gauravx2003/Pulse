# Proposal

## Why

The organization is moving from functional departments to cross-functional PODs, each owning one product module end to end. The initial PODs are RUM / APM, Logs and Network Monitoring.

- The whole POD owns its delivery outcomes.
- PMG, Backend, Frontend and QA are primary roles: a person's core expertise, not a limit on the work they do.
- People can belong to several PODs. Shared people work according to business priority and demand, not to a fixed percentage split.

Management needs to see four things: the contribution people actually made, their current workload, their forecast availability, and who has capacity for upcoming work. That turns utilization reporting into active workload and resource management.

The first prototype was built on planned percentage allocations. Review rejected that model. A 30% allocation to Logs reads as a ceiling on someone's contribution, it costs RM administration, and it produced utilization figures over an invented denominator.

Pulse has no POD data yet. So this change stays a **frontend-only prototype on deterministic mock data**, inside Team utilization, for a management demonstration. It revises the first prototype, keeping everything that still applies.

## What Changes

- **People / PODs switch on Team utilization.** Unchanged:
  - People stays the default and runs exactly as today.
  - PODs shares the period selector, and the view choice is remembered.
- **BREAKING (prototype only): percentage allocation is removed.**
  - Gone: the allocation inputs, totals across PODs, the 100% guard, allocation-based FTE, capacity and utilization, planned-versus-actual comparisons, and rebalancing by allocation.
  - No hidden percentage replaces them, and no person's capacity is split equally across their PODs.
- **Dedicated and shared membership.**
  - The classification is derived from active memberships: one membership makes a person Dedicated, two or more Shared, none Unassigned.
  - Membership never limits contribution. Effort outside a person's memberships stays visible.
- **Simpler Manage PODs.**
  - Kept: POD picker, create and edit, name, unique code, lead, active status, add and remove members, Save, Cancel and Reset demo data.
  - The members list shows each person's primary role, Dedicated or Shared, their other PODs (expandable), and their total active memberships.
- **Ownership through one Jira project.**
  - All work lives in `MOTADATA`.
  - Each POD maps to a value of a **proposed** single-select custom field "Owning POD". The dialog shows a read-only JQL preview, for example `project = MOTADATA AND "Owning POD" = "Logs"`, and the number of mock items that match.
  - Values are unique across PODs.
  - Work with no matching value is shown as **Unmapped work**.
  - Nothing is written to Jira, and editing a mapping never changes an item.
- **One employee, one workload forecast, many views.**
  - POD intelligence extends Team utilization. It is not a parallel utilization system.
  - Each person's daily utilization and remaining-sprint forecast follow the existing Team utilization contract and calculation:
    - remaining hours of open issues ÷ (working days left × 6 h focus)
    - the same value on each future day
    - leave, visits and holidays excluded
    - People's bands, tooltips and breakdowns
  - POD views filter people by membership and keep their global figures, so a Shared person shows the same forecast in every POD.
  - No new workload engine, capacity convention or forecast horizon. Because the prototype has no POD data, a mock adapter produces the existing `/utilization/team` response, with formulas mirrored line for line from the Java functions.
- **Capacity accounting that counts each person once.**
  - Dedicated capacity per POD and a shared pool at the organization level, in the existing period convention (working days × 8 h).
  - Attributed POD effort split into dedicated, shared and non-member effort.
  - No combined POD utilization percentage.
- **Member utilization and forecast** (a prominent section of the POD detail).
  - People's heatmap rows and live table figures for the POD's members: open, stale and overdue issues, work and capacity in days, forecast with band, and free focus hours.
  - Added: role (context only), Dedicated/Shared, and effort here and elsewhere.
  - The drill-down reuses People's forecast breakdown, adding owning PODs, contribution by POD and activity, and completed items.
  - Issues without an estimate are flagged as possibly understating the forecast, which keeps Pulse's calculation.
- **Best capacity fit (advisory).**
  - For an unassigned or upcoming POD ticket, the POD's members are ranked by free capacity after assignment from the existing forecast, then by forecast utilization.
  - Each member shows their daily utilization and forecast days, before and after, their open issues and their excluded days.
  - No skills, familiarity or designation are used. Role is context, and history never ranks.
  - Only members free for more work by the existing rebalance rule (under 60%, not onboarding, capacity left, no overdue work) are offered. Others are listed with the reason, and RM can still choose them.
  - Each offered member shows their sprint fit after assignment.
  - Labels are Best capacity fit, Available for assignment and Would exceed capacity. RM or the POD lead decides.
- **Simulated assignment.**
  - It adds the ticket to the person's open issues and recomputes their forecast with the same formula.
  - Assignments accumulate across PODs, can be undone or reset, never change history, and never reach Jira.
- **Shared resources, rebuilt.** Actual effort per POD (descriptive), the person's one forecast, remaining hours per POD from their open issues, and an Overloaded indicator; with a cross-POD matrix.
- **Unassigned work against free capacity.**
  - Per POD and for the organization, with each person counted once in the organization line, and shortfalls shown.
  - This replaces capability-based demand planning.
- **Revised overview** that answers the management questions:
  - who is delivering
  - where the remaining work is
  - who is consuming shared people
  - who is available
  - where unassigned work exceeds capacity
  - which POD needs attention
- **Kept from the first prototype:**
  - POD effort distribution and the cross-functional contribution matrix
  - work item, status, bottleneck, blocked, stale and quality reporting
  - the work item drawer, the heatmap (now global load), deterministic data, Demo labelling and local persistence (new version, safely replacing the old state)

No backend, database, API, Jira, permission, calculation-engine or appraisal change.

## Capabilities

### New Capabilities

- `work/pod-utilization`: cross-functional POD workload and resource management.
  - Membership classification, capacity accounting and contribution.
  - The reuse of Team utilization's per-person daily utilization and forecast.
  - Advisory capacity fit and its simulation, shared resources, and unassigned work against free capacity.
  - The POD overview, POD detail and management dialog.
  - The prototype constraints: mock data, demo labelling and local persistence.

  The production integration is recorded as future work, not as requirements of this change.

### Modified Capabilities

- `work/team-utilization`: the screen gains the People / PODs view switch. The People view keeps every existing requirement unchanged.

## Impact

- **Frontend only**, in `frontend/src/modules/utilization/`:
  - `TeamUtilizationView.vue` keeps its switch. Its tooltip and breakdown helpers move, as a pure move, to `heatmapPresentation.js`; the People template is unchanged.
  - The `pods/` folder is revised. Pure modules:
    - `podMock.js`: seed and period history
    - `podTeamAdapter.js`: the Team utilization contract
    - `podMetrics.js`: history metrics, plus capacity fit and simulation over the contract
    - `podStore.js`: memberships, mappings and simulated assignments

    Views:
    - overview, detail, member drawer, assignment drawer, shared resources, capacity, manage dialog and item drawer
- **Reuses Team utilization:**
  - the `/utilization/team` response contract (people, heatmap, forecast, unassigned, KPIs)
  - its calculations, mirrored in `pods/podTeamAdapter.js` with parity tests: `dayUtilization`, `Workload.live`, `TeamViews.forecast`, `heatmapRow`, `Workload.band`
  - its presentation: the forecast and day tooltips and breakdown lines move unchanged from `TeamUtilizationView.vue` into a shared `heatmapPresentation.js`, used by People and PODs
  - the rebalance rule for who is free for more work, its projection formula, and its suggestion (without skill matching), applied per POD
  - the existing aggregations: `closedKpis`, `liveKpis` and `plannedKpis`; the period breakdown's per-issue hours for POD effort; the commitment definition for delivery
  - the existing rules for stale issues, phase bottlenecks and production bugs; the sprint fit (`ActionCenter.forecast`) for due-date clashes; the planned-sprint layout for upcoming tickets; utilization by sprint for releases
  - the Action Center workload triggers as POD Attention reasons
- **Reuses existing UI:**
  - `PlTable`, `PlDrawer`, `PlModal`, `PlTabs`, `PlField`, `PlAlert`, `PlConfirm`, `StatTile`, `UtilizationMeter`, `TeamHeatmap`, `Badge` and `BuildPie`
- **No new dependencies.** The `node --test` unit tests and `e2e/pods.spec.js` are revised.
- **Backend, database, `/api/v1`, Jira connectors, CalcService, Action Center, appraisal, users and permissions:** untouched.
- **Reversible:** delete `pods/` and the switch, and the screen is back to what it is today. The browser key is versioned, and the stale v1 key is removed on load.
