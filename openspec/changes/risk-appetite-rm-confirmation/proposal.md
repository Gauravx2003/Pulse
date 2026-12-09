# Proposal

## Why

The team does not use a `risk` label in Jira, so "Early risks & blockers raised" depends on a workflow nobody follows. All three Risk Appetite data parameters also count raw tool signals automatically, so a spike or a "refactor" PR moves a person's culture score without anyone checking that it was real risk-taking. Managers want to verify these signals before they count.

## What Changes

**Detection without the `risk` label**
- Pulse detects Risk Appetite candidates from three Jira and TFS signals:
  - **Early risk / blocker raised:** the assignee moves their issue to a Blocked or Waiting status, or adds an "is blocked by" link, before the issue's End Time (Dev) passes (or its due date, when there is no End Time (Dev)).
  - **POC / spike / R&D:** a finished issue of type Spike, or with `POC` or `R&D` in its summary.
  - **Core refactor / performance PR:** a merged TFS pull request with `refactor` or `perf` in its title.
- The `risk` label is no longer read anywhere.

**Every candidate goes through the manager**
- The `effort.detect-extra` job saves each candidate as a pending extra-mile item of a new kind, "Confirmed early risk / POC", crediting Risk Appetite.
- Pending items appear with ✓ Confirm and ✕ Reject in the Action Center (Do today), in Effort → Unplanned & extra work, and in Culture values → Risk Appetite.
- **BREAKING (scores):** the three Risk Appetite parameters ("POCs, spikes & R&D tasks delivered", "Early risks & blockers raised", "Core refactoring / perf PRs") count only manager-confirmed items of their own signal. A pending or rejected item never counts.
- A parameter with no confirmed items is not applicable. When none of the three has a confirmed item, Risk Appetite falls back to the 360° rating, so nobody loses score for a signal that was never verified.
- A confirmed item earns extra-mile points (default 1.0) through the normal bonus.

**Rules & thresholds**
- New rule "Confirmed early risk / POC" (default 1.0 point, credits Risk Appetite) under Monthly effort & extra-mile points.
- Risk Appetite parameter descriptions no longer mention the `risk` label and say that only confirmed items count.

**Demo data**
- Seeded culture signals no longer give "Jira label “risk”" as a source. The demo extra items get a few pending Risk Appetite candidates so the confirm flow can be tried.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `work/effort-extra-mile`: detection gains the Risk Appetite candidate kind (1 point, credits Risk Appetite), and its items are saved as pending for review.
- `culture/culture-values`: Risk Appetite data parameters count only manager-confirmed candidates, with no `risk` label, and are not applicable when nothing is confirmed; the Risk Appetite detail lists pending candidates with Confirm and Reject.
- `insight/action-center`: Do today shows each pending Risk Appetite candidate as its own item with in-place Confirm and Reject.

## Impact

- **Backend:** effort detection (`work.extraDetected`, `effort.detect-extra`), effort kinds and credits, the work culture inputs for Risk Appetite, culture parameter descriptions, the rule catalogue (`pts.risk`), and a migration that allows the new `extra_items` kind.
- **Frontend:** the Risk Appetite value detail gets a pending candidates list with Confirm and Reject. The effort item label and the rules field mapping get the new kind.
- **Data:** new seed files (applied seeds are checksum-locked): the culture signal source labels and demo pending Risk Appetite candidates. Rule defaults come from the rule catalogue.
- **APIs:** none new. The existing effort confirm and reject endpoints are reused, with the same `effort.confirm` permission.
