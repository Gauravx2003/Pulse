# Spec Delta

## Purpose

Lets management run cross-functional PODs as an extension of Team utilization: one employee, one workload forecast, many views. It shows POD contribution and delivery, each member's existing daily utilization and remaining-sprint forecast, the people with the most capacity for unassigned work, and simulated assignments, all without percentage allocations. In this change it is a frontend prototype on deterministic mock data that conforms to the existing Team utilization response, clearly labelled as demo data.

## ADDED Requirements

### Requirement: Prototype isolation
The PODs view SHALL use only local mock data and browser storage. It SHALL make no request other than the period list the screen already reads. It SHALL write nothing to Pulse records, users, permissions or Jira, and SHALL assign no Jira ticket.

#### Scenario: No backend writes
- **WHEN** a manager edits memberships, edits an Owning POD mapping, confirms a simulated assignment and resets the demo data
- **THEN** no request other than reading the period list is sent, and the People view's figures are unchanged

### Requirement: Demo data labelling
Every PODs surface SHALL be visibly marked as demo data. That means a notice at the top saying the figures are illustrative and are not drawn from Jira or Pulse records, and a Demo badge on each card. Simulated assignments SHALL carry a Simulated badge. Mock people SHALL have fictional names, and mock work items SHALL use mock `MOTADATA-` keys.

#### Scenario: Notice shown
- **WHEN** a manager opens the PODs view
- **THEN** a "Demo data" notice is shown above the content, and each card title carries a Demo badge

### Requirement: Deterministic data
Mock data SHALL be generated deterministically. Period history SHALL depend only on the selected period. The live sprint's forecast SHALL use a fixed demo date in the active sprint, in place of today. The same inputs SHALL always show the same figures, and sprint, month and release periods SHALL each have data.

#### Scenario: Same period, same figures
- **WHEN** a manager views Sprint 43, switches to a month, then back to Sprint 43
- **THEN** every Sprint 43 figure is identical to the first view

### Requirement: History and forecast are distinguished
Figures about the selected period (effort, delivery, quality, logged daily utilization) and the live sprint's forecast (remaining-sprint utilization, free capacity, capacity fit) SHALL be labelled apart. As in People, forecast figures SHALL be shown for the live sprint only. Other periods SHALL say where the forecast is available. Historical contribution shares SHALL be described as descriptive, never as planned targets.

#### Scenario: Outside the live sprint
- **WHEN** a manager opens a POD for a closed sprint
- **THEN** its history is shown, and the forecast and capacity fit sections say they are shown for the live sprint, with a control to switch to it

### Requirement: No percentage allocation
The PODs view SHALL NOT ask for, store, display or derive a percentage allocation of a person to a POD. It SHALL NOT validate memberships against a percentage limit, SHALL NOT split a person's capacity across their PODs, and SHALL NOT show planned-versus-actual allocation. No POD utilization percentage SHALL be calculated over a shared-capacity denominator.

#### Scenario: Joining a third POD
- **WHEN** a manager adds a person who is already in two PODs to a third POD and saves
- **THEN** the save succeeds with no percentage input or check, and the person shows as Shared with 3 active memberships

### Requirement: Membership classification
A person's classification SHALL be derived from their memberships in active PODs: one makes them Dedicated, two or more Shared, none Unassigned. It SHALL NOT be maintained separately. Classification SHALL NOT restrict where a person's effort can be recorded.

#### Scenario: Becoming shared
- **WHEN** a Dedicated Logs member is added to Network Monitoring and the change is saved
- **THEN** they show as Shared in both PODs, in Manage PODs and in Shared resources, without a reload

#### Scenario: Inactive POD
- **WHEN** a person belongs to Logs and to an inactive POD
- **THEN** they show as Dedicated

### Requirement: Membership, ownership and contribution are separate
The mock data SHALL keep separate: primary role, POD membership, work item owning POD, assignee, contributor, activity type and effort hours. Each item SHALL have at most one owning POD. Each effort entry SHALL have one contributor, one item and one activity type. Effort SHALL count toward a POD only through the items it owns, whoever logged it. A person MAY contribute to an item they are not assigned to.

#### Scenario: Contribution outside membership
- **WHEN** a Logs member logged effort on a Network Monitoring item
- **THEN** Network Monitoring counts it as non-member effort, and the person's row shows it as effort on other PODs

#### Scenario: Removing a member keeps effort
- **WHEN** a member is removed from a POD whose items they worked on
- **THEN** their effort stays in the POD's attributed effort as non-member effort

### Requirement: Primary role is context
A primary role (PMG, Backend, Frontend or QA) SHALL describe a person's core expertise and SHALL be shown as context only. It SHALL NOT restrict the activity types their effort can carry, and SHALL NOT affect who is offered for a ticket or in what order.

#### Scenario: QA engineer offered
- **WHEN** a QA member at 25% forecast belongs to the POD of an implementation ticket
- **THEN** they are offered and ordered by free capacity like everyone else, with their role shown

### Requirement: Owning POD mapping
Every work item SHALL belong to the single Jira project MOTADATA. A POD's ownership SHALL be configured as one value of a proposed single-select field named "Owning POD". The dialog SHALL show the project read-only, the value, a read-only JQL preview, and the number of matching mock items. It SHALL state that the field is a proposed Jira configuration, not a verified existing field. Values SHALL be unique across PODs, ignoring case. Editing a mapping SHALL NOT change any item.

#### Scenario: JQL preview
- **WHEN** a manager views the Logs mapping
- **THEN** the dialog shows `project = MOTADATA AND "Owning POD" = "Logs"` and the count of matching mock items

#### Scenario: Duplicate value refused
- **WHEN** a manager sets a new POD's value to "logs" while Logs uses "Logs"
- **THEN** Save is refused, naming the POD that already uses the value

#### Scenario: Value with no items
- **WHEN** a manager changes a POD's value to one no mock item carries
- **THEN** the dialog shows 0 matching items and warns before saving, and no item's field value changes

### Requirement: Unmapped work
Items whose Owning POD value matches no active POD SHALL be shown as Unmapped work. They SHALL be counted in total effort and in the global workload of their assignees, but not in any POD's figures.

#### Scenario: Unmapped in totals
- **WHEN** the period's total effort is summed
- **THEN** the attributed effort of all PODs plus Unmapped effort equals the total effort

### Requirement: Existing utilization and forecast are reused
Each person's daily utilization, remaining-sprint forecast, band and live table figures SHALL follow the existing Team utilization contract and calculation:
- a past day's utilization from that day's hours, as in People
- a forecast of remaining hours of open issues ÷ (working days left in the sprint × focus hours)
- the same forecast value on every working day from today on
- leave, visits and holidays left out and listed
- `NO_CAPACITY` when no working day is left
- the bands Under, Healthy, At capacity, Over and Critical

A sprint that has not started SHALL show People's planned load. A release SHALL show utilization by sprint, as People does. Stale issues, phase bottlenecks, production bugs, team utilization, commitment and the overloaded and under-utilized counts SHALL use the existing Pulse rules and definitions. The PODs view SHALL NOT introduce another workload calculation, capacity convention, forecast horizon or threshold. Tooltips and breakdowns SHALL read the same as People's.

#### Scenario: Forecast formula
- **WHEN** a person has 5 working days left in the live sprint and 36 h remaining on open issues
- **THEN** their forecast reads 120% (36 h ÷ 30 h capacity left), band Over, on each of the 5 days

#### Scenario: Existing stale rule
- **WHEN** an open POD item has been idle for 3 days, with the stale rule at 2 days
- **THEN** it counts as stale in the POD and in its assignee's People figures alike

#### Scenario: Leave in the remaining sprint
- **WHEN** a person has 2 leave days among the 5 days left
- **THEN** their capacity left reads 3 days × 6 h = 18 h, and the 2 days show Leave and are listed as excluded

### Requirement: One forecast per person
A person's capacity and forecast SHALL exist once, however many PODs they belong to. Every POD view SHALL show a person's global daily utilization and forecast, filtered by membership but never recalculated per POD. A Shared person SHALL show the identical forecast in every associated POD and in Shared resources. Organization capacity and the shared pool SHALL count each person once, and no Shared person's capacity SHALL be added to a POD.

#### Scenario: Same forecast in every POD
- **WHEN** a Shared engineer belongs to RUM / APM, Logs and Network Monitoring
- **THEN** their heatmap row, forecast utilization and capacity left are identical in all three PODs and in Shared resources

#### Scenario: Shared person not multiplied
- **WHEN** a Shared person with 80 working h in the period is a member of three PODs
- **THEN** organization capacity includes 80 h for them once, and no POD's dedicated capacity includes them

### Requirement: Dedicated capacity
For each POD the view SHALL show dedicated members, dedicated capacity, dedicated effort on the POD, dedicated effort elsewhere, and dedicated utilization across all work. It SHALL show the share of dedicated capacity used by the POD as a separate, distinctly labelled figure. Dedicated capacity and utilization SHALL equal Team utilization's period capacity and team utilization calculated over the dedicated members' rows. Attributed effort SHALL be the per-issue hours of People's period breakdown, grouped by owning POD.

#### Scenario: Dedicated figures
- **WHEN** a POD has two dedicated members with 80 and 72 working h who logged 110 h on its items and 20 h elsewhere
- **THEN** dedicated capacity reads 152 h, dedicated utilization reads 86% (130 / 152), and "used by the POD" reads 72% (110 / 152)

### Requirement: Shared resource pool
The view SHALL show one organization-level shared pool:
- unique Shared people
- their capacity and actual effort across PODs and Unmapped work
- pool utilization (period)
- the live sprint's free capacity: Σ of capacity left minus remaining hours, with overloaded people adding 0

#### Scenario: Pool counts people once
- **WHEN** four Shared people belong to two or three PODs each
- **THEN** the pool shows 4 people and the sum of their four capacities

### Requirement: POD attributed effort
Each POD SHALL show attributed effort, split into dedicated, shared and non-member effort, with the split summing to the total. POD figures SHALL be effort, delivery and workload measures, not a combined POD utilization percentage.

#### Scenario: Split reconciles
- **WHEN** a manager opens a POD
- **THEN** dedicated + shared + non-member effort equals its attributed effort

### Requirement: Delivery completion
Completion SHALL be committed tickets that are Done ÷ committed tickets, for a POD and overall. With no committed tickets it SHALL show "—".

#### Scenario: Completion rate
- **WHEN** a POD committed 20 tickets and 15 of them are Done
- **THEN** its completion reads 75%

### Requirement: Unique headcount
Unique members SHALL count each person once across active PODs.

#### Scenario: No double count
- **WHEN** 3 PODs have 8, 7 and 6 members and 3 people belong to two PODs each
- **THEN** Unique members reads 18

### Requirement: Global workload
A person's forecast SHALL count all their open issues in the live sprint, from every POD and from Unmapped work, plus their confirmed simulated assignments, exactly once each. A POD view MAY show how much of a person's remaining hours belong to that POD, but their forecast and band SHALL be the global ones.

#### Scenario: Overloaded despite low local work
- **WHEN** a Shared person has 30 h left and open issues with 6 h remaining in RUM / APM, 18 h in Logs and 12 h in Network Monitoring
- **THEN** every view shows their forecast at 120%, and RUM / APM shows their 6 h of RUM work beside that global forecast

### Requirement: Missing estimates are flagged
An open issue with no estimate SHALL keep its existing remaining-hours result in the forecast, and SHALL be flagged wherever it affects a figure. A person with such issues SHALL show a note that their forecast may be understated. An unestimated ticket in the assignment panel SHALL require RM to enter hours before projections are shown.

#### Scenario: Understated forecast
- **WHEN** a person has one open issue with no estimate
- **THEN** their forecast is unchanged, and it carries the note "1 open issue without an estimate counts as 0 h — this forecast may be understated"

### Requirement: Overload and availability
A person SHALL count as overloaded when their forecast exceeds 100%, and as available for more work when it is below 60%, as Team utilization's KPIs count them. Band tones SHALL be People's.

#### Scenario: Band edges
- **WHEN** two people's forecasts are 100% and 101%
- **THEN** they read At capacity and Over, and only the second counts as overloaded

### Requirement: Member utilization and forecast
A POD's detail SHALL show a prominent Member utilization and forecast section. It SHALL hold People's daily heatmap rows and People's live table figures for the POD's members:
- open, stale and overdue issues
- work and capacity in days
- forecast utilization with its band
- free capacity in focus hours

To these it SHALL add primary role (context only), Dedicated/Shared, and effort on this POD and on other PODs in the period. Non-members who contributed to the POD's items SHALL be listed and marked. It SHALL be sortable, filterable by role, membership and band, and sorted by name by default. It SHALL state that issue counts do not measure productivity.

#### Scenario: Filter
- **WHEN** a manager filters the member table by band Under
- **THEN** only members whose forecast band is Under are listed

### Requirement: Member drill-down
Opening a member SHALL show the People forecast breakdown:
- capacity left as working days × focus hours
- remaining hours ÷ capacity left
- the open issues behind it, each with its owning POD
- excluded days

It SHALL also show completed items, contribution by POD and by activity type (descriptive), and tickets the member contributed to without being their assignee, listed apart from assigned tickets.

#### Scenario: Contributor without assignment
- **WHEN** a member contributed effort to a ticket assigned to someone else
- **THEN** the drawer lists that ticket under contributions, not under open assigned issues

### Requirement: Best capacity fit
RM SHALL be able to select an unassigned ticket of a POD and see its key, title, owning POD, priority, due date and remaining hours. A ticket in a sprint that has not started SHALL be evaluated against that sprint's planned load.

RM SHALL see the POD's members split by Team utilization's rebalance rule for being free for more work: forecast below 60%, not onboarding, capacity left, and no overdue issues. Free members SHALL be ordered by free capacity after assignment (capacity left − remaining hours − ticket hours), most first, then by lower forecast, then by name.

Each member SHALL show:
- their daily utilization and forecast days
- their forecast before and after, using the rebalance projection
- free hours before and after
- the sprint fit after assignment (the share of their open work that fits in due-date order, and any issue that would carry over)
- their open issues with owning POD
- excluded days
- a one-line reason

Primary role, skills, historical utilization, ticket counts and experience SHALL NOT affect the order or the labels. Labels:
- **Best capacity fit:** the first free member at 85% or less after assignment whose sprint fit stays complete
- **Available for assignment:** other free members at 100% or less
- **Would exceed capacity:** free members above 100%

#### Scenario: Forecast availability, not history
- **WHEN** Employee A logged 80–102% on past days with a 33% forecast (10 h of 30 h), and Employee B logged about 10% with a 70% forecast (21 h of 30 h)
- **THEN** A is offered for a new ticket, and B is listed as not free for more work, at 70%

#### Scenario: Capacity-weighted
- **WHEN** C is at 50% of 30 h left and D at 40% of 12 h left
- **THEN** C (15 h free) is listed above D (7.2 h free)

#### Scenario: Projection
- **WHEN** a member has 30 h left and 6 h remaining, and the ticket needs 12 h
- **THEN** they show 20% → 60%, 24 h → 12 h free, and Best capacity fit

#### Scenario: Due-date clash
- **WHEN** adding the ticket would push one of a member's issues past the capacity left before its due date
- **THEN** their sprint fit drops below 100% with that issue named, and they are not the Best capacity fit

#### Scenario: Hours change
- **WHEN** RM changes the ticket's hours from 12 to 24
- **THEN** every member's projection and label is recalculated

#### Scenario: Unestimated ticket
- **WHEN** RM selects a ticket with no estimate
- **THEN** no projection is shown until RM enters hours, and the panel says the forecast would count it as 0 h

### Requirement: Members not free for more work
A member with a forecast of 60% or more, overdue issues, an onboarding plan, or no working day left SHALL be listed as not free for more work, with the reason and their figures. RM MAY still simulate them, because RM decides.

#### Scenario: Overdue member
- **WHEN** a member at 20% forecast has one overdue issue
- **THEN** they are listed as not free for more work, with the reason to finish overdue work first

### Requirement: Per-POD rebalance suggestion
A POD's detail SHALL show Team utilization's rebalance suggestion over its members, without skill matching. That means moving the largest To Do issue of the most loaded member above 100% to a free member, with both projected loads, in People's Suggestion style. It SHALL be advisory and SHALL NOT link to a Jira reassignment.

#### Scenario: Suggestion shown
- **WHEN** a Shared member of Logs is above 100% with a To Do issue, and another Logs member is free for more work
- **THEN** the Logs detail shows the suggestion with both members' current and projected loads

### Requirement: No capacity fit
When no free member stays at or under 100% after assignment, the panel SHALL say that no member has enough capacity left in the sprint. It SHALL suggest reprioritising existing work, splitting the ticket, moving it to a later sprint, or including other people.

#### Scenario: Ticket nobody can absorb
- **WHEN** RM selects a 36 h ticket and the freest free member has 30 h left and nothing remaining
- **THEN** the no-capacity message and the four options are shown

### Requirement: Recommendations are advisory
Capacity fit SHALL be presented as a suggestion about capacity only, never technical suitability. RM or the POD lead SHALL make the decision. Nothing SHALL take effect without explicit confirmation, and nothing SHALL be assigned automatically.

#### Scenario: Nothing auto-applies
- **WHEN** a ticket has a Best capacity fit and RM closes the panel without confirming
- **THEN** the ticket stays unassigned

### Requirement: Assignment simulation
Before confirmation, RM SHALL see the member's forecast, band and free hours before and after. Confirming SHALL add the ticket as an open issue with the entered hours, and recalculate that person's forecast with the existing formula. The ticket SHALL leave the unassigned list. Every view showing that person, every later capacity fit in any POD, and the KPIs SHALL update.

A ticket SHALL be simulated at most once; re-simulating replaces the earlier assignment. Simulation SHALL NOT change logged days, effort or period figures. Simulated assignments SHALL persist locally and SHALL be undoable one by one or reset together.

#### Scenario: Sequential assignments accumulate
- **WHEN** RM confirms a 12 h ticket for a member at 6 h of 30 h, then opens a ticket in another POD
- **THEN** that member shows 60% and 12 h free in the second ticket's list

#### Scenario: History unchanged
- **WHEN** RM confirms a simulated assignment
- **THEN** every logged day, period effort figure, effort distribution and contribution matrix is unchanged

#### Scenario: Undo
- **WHEN** RM undoes a simulated assignment
- **THEN** the ticket returns to the unassigned list and the person's forecast returns to its earlier value

### Requirement: Shared resources
A Shared resources view SHALL list each Shared person with:
- primary role and associated PODs
- actual effort per POD and its distribution (period)
- their one forecast utilization and band, capacity left and free hours
- their remaining hours per POD and on Unmapped work, from their open issues
- an Overloaded indicator above 100%

It SHALL include a cross-POD matrix of actual effort and remaining hours. The distribution SHALL be labelled descriptive, not a planned target.

#### Scenario: Shared person's matrix
- **WHEN** a manager opens Shared resources in the live sprint
- **THEN** each Shared engineer shows actual effort and remaining hours for each of their PODs, the same forecast as in each POD, and Overloaded when it exceeds 100%

### Requirement: Unassigned work against free capacity
A capacity view SHALL show, for the live sprint, each POD's unassigned remaining hours and unestimated unassigned tickets, next to the free capacity of its members. Shared members SHALL be marked as also available to their other PODs, and their capacity as possible, not reserved. An organization line SHALL count each person's free capacity once, and SHALL show any shortfall. Overloaded people SHALL add no free capacity.

#### Scenario: Organization shortfall
- **WHEN** unassigned work totals 150 h and the organization's free capacity, counting each person once, is 120 h
- **THEN** the organization line shows a 30 h shortfall, and no Shared person's free hours are added twice

### Requirement: POD overview
The overview SHALL show:
- **KPIs:** active PODs, unique members split into Dedicated and Shared, organization capacity, attributed effort, dedicated capacity, shared effort consumed, delivery completion, remaining hours of open issues, people available for more work (forecast under 60%), overloaded people (over 100%), unassigned items and blocked items
- **a POD comparison:** dedicated and shared members, dedicated capacity, attributed effort, shared effort consumed, committed and completed, completion, remaining hours, unestimated work, unassigned hours, blocked items, production bugs, and Attention reasons drawn from existing Pulse triggers (Critical band, stale issues, stale share, High-severity stalled items), plus unassigned hours above free capacity and unestimated work
- **a list** of people available for more work
- **a list** of unassigned tickets, each opening its capacity fit

The comparison SHALL be sorted by POD name by default. It SHALL NOT rank POD productivity by effort, utilization or ticket count. Clicking a POD SHALL open its detail.

#### Scenario: Drill-down
- **WHEN** a manager clicks the Network Monitoring row
- **THEN** the Network Monitoring detail opens with a Back to PODs control

#### Scenario: Attention reasons
- **WHEN** a POD has a member in the Critical band and unassigned hours above its members' free capacity
- **THEN** its Attention cell lists both reasons, with no score

### Requirement: POD detail
A POD's detail SHALL show:
- its capacity and effort KPIs
- member utilization and forecast
- its unassigned and upcoming tickets
- effort distribution and the cross-functional contribution matrix
- status distribution and filterable work items
- phase bottlenecks, blocked and stale work
- production bugs

#### Scenario: Item filters
- **WHEN** a manager filters the work items by status Blocked
- **THEN** only blocked items of that POD are listed, and clearing the filter restores all of them

#### Scenario: Item detail
- **WHEN** a manager clicks a work item or a stalled item in Phase bottlenecks
- **THEN** a drawer shows the item's owning POD value, status, assignee, effort by contributor, estimate flag, phase days and blocked reason

### Requirement: POD effort distribution
A POD's detail SHALL show its effort across Requirements & Analysis, Implementation, Testing & Validation, Support & Bug Fixes and Other Activities, with hours and the percentage of its attributed effort. The percentages SHALL be labelled as a share of effort, never utilization. With no effort, the shares SHALL show "—".

#### Scenario: Share of effort
- **WHEN** a POD has 100 h of effort, 40 h of it on Implementation
- **THEN** Implementation reads 40 h and 40% of effort

### Requirement: Cross-functional contribution
A POD's detail SHALL show a matrix of contributors' primary roles against the work types, in hours, with row and column totals. Non-member effort SHALL count under the contributor's role. Role-level views SHALL NOT be presented as the primary measure of POD performance.

#### Scenario: Cross-role work visible
- **WHEN** QA engineers logged 6 h of Implementation on a POD's items
- **THEN** the QA row's Implementation cell reads 6 h

### Requirement: Effort reconciliation
The effort distribution total and the matrix total SHALL each equal the POD's attributed effort. The matrix's column totals SHALL equal the distribution. A person's issue hours across PODs plus Unmapped SHALL equal the issue hours of their People period breakdown.

#### Scenario: Totals agree
- **WHEN** a manager opens a POD whose attributed effort reads 621 h
- **THEN** the effort distribution and the contribution matrix both total 621 h

### Requirement: POD management
A Manage PODs dialog SHALL:
- create and edit PODs: name, unique code, lead, active status and Owning POD value
- add and remove members from the roster, with no percentage input

Its members list SHALL show name, primary role, Dedicated or Shared (as it will be after saving), other POD memberships (expandable), total active memberships, and Remove. Saved changes SHALL update the overview, detail and shared resource views at once.

#### Scenario: Other PODs expand
- **WHEN** a manager expands a Shared member's other memberships
- **THEN** every POD that person belongs to is listed

### Requirement: Demo persistence and reset
PODs, memberships, mappings and simulated assignments SHALL persist in versioned, namespaced browser storage across reloads. Older prototype state SHALL be discarded safely. Missing, corrupt or outdated data SHALL fall back to the seed. Reset demo data, once confirmed, SHALL restore the complete seed and remove all simulated assignments.

#### Scenario: Old state discarded
- **WHEN** a browser holds state from the allocation-based prototype
- **THEN** the PODs view loads the revised seed, and no allocation appears

#### Scenario: Reset
- **WHEN** a manager confirms Reset demo data
- **THEN** only the three seeded PODs, their seed memberships and mappings remain, and the unassigned queue is restored

### Requirement: No performance ranking
The PODs view SHALL NOT rank or label people by performance, utilization or productivity. People tables SHALL sort by name by default. It SHALL NOT show individual cross-functional scores, or contribution targets or quotas by role or work type.

#### Scenario: Default member order
- **WHEN** a manager opens a POD's members
- **THEN** they are listed alphabetically, with no rank or top/bottom labels
