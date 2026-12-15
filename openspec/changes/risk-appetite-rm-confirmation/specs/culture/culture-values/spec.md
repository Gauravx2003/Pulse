# Spec Delta

## ADDED Requirements

### Requirement: Risk Appetite counts confirmed candidates only
The Risk Appetite data parameters "POCs, spikes & R&D tasks delivered", "Early risks & blockers raised" and "Core refactoring / perf PRs" SHALL each count only the person's manager-confirmed Risk Appetite candidates of their own signal in the quarter. Pending and rejected candidates SHALL never count, and no parameter SHALL read a Jira `risk` label.

#### Scenario: Pending does not count
- **WHEN** a person has 2 pending and 1 confirmed POC / spike candidates in the quarter
- **THEN** "POCs, spikes & R&D tasks delivered" shows 1

#### Scenario: Confirm moves the score
- **WHEN** a manager confirms a pending early risk candidate
- **THEN** "Early risks & blockers raised" rises by 1 on the next read of Risk Appetite

#### Scenario: Rejected never counts
- **WHEN** a manager rejects a refactor / performance candidate
- **THEN** "Core refactoring / perf PRs" does not count it

### Requirement: Risk Appetite with nothing confirmed
A Risk Appetite parameter with no confirmed candidate SHALL be not applicable and left out. When none of the three has a confirmed candidate, the Risk Appetite data signal SHALL be not applicable, so the value is scored from the 360° rating and extra-mile bonus alone.

#### Scenario: No confirmed candidates
- **WHEN** a person has only pending candidates
- **THEN** all three parameters show not applicable and Risk Appetite equals the 360° rating plus the extra-mile bonus

### Requirement: Pending Risk Appetite candidates in the value detail
The Risk Appetite detail view SHALL list the person's pending candidates with their signal, evidence and date, and a link that opens the issue in Jira, or the pull request in TFS, in a new tab. A viewer allowed to confirm the person's effort items SHALL see Confirm and Reject on each, and other viewers SHALL see the list without the actions.

#### Scenario: Manager confirms from Culture values
- **WHEN** a manager clicks Confirm on a pending candidate in Culture values → Risk Appetite
- **THEN** it leaves the pending list and appears in the confirmed extra-mile items and the parameter table

#### Scenario: Employee view
- **WHEN** an employee opens their own Risk Appetite detail
- **THEN** their pending candidates show as Awaiting manager, without Confirm or Reject
