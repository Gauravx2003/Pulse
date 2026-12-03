# Spec Delta

## MODIFIED Requirements

### Requirement: Pillar inputs in v1
In v1 the Delivery pillar score SHALL be read from seeded per-person pillar values.
- The Quality pillar SHALL be computed from bugs as under "Quality pillar from bugs", and read from the seeded value only when the person's team has no synced bugs in the quarter.
- The Growth pillar SHALL be the seeded value averaged with the training score once a final training rating exists.
- The Culture and OKR pillars SHALL be computed by the service.

The performance index SHALL combine these five values with the rule weights, normalized when the weights do not total 100.

#### Scenario: Seeded Delivery and Quality
- **WHEN** the index is calculated for a seeded person whose team has only seeded bugs
- **THEN** Delivery and Quality are the seeded values and Culture and OKR are the calculated pillars

#### Scenario: Growth with a final training rating
- **WHEN** a person has a final training rating of 4.0 and a seeded Growth value of 3.8
- **THEN** the Growth pillar is their average, 3.9

#### Scenario: Weights not totalling 100
- **WHEN** the index weights total 110
- **THEN** the index is divided by 110 so it stays on the 1–5 scale

## ADDED Requirements

### Requirement: Quality pillar from bugs
For a quarter the Quality pillar SHALL average a personal score (the reopen rate of the bugs the person fixed) and a team score (the share of the team's bugs reported in the quarter that reached production), each banded 1–5 by an editable rule. A person who fixed no bugs SHALL get the team score alone, never a penalty. The payload SHALL show both rates, their bands and counts.

#### Scenario: Both halves
- **WHEN** a person fixed 20 bugs (1 reopened, 5%) and 18% of the team's bugs reached production, with default bands
- **THEN** the personal score is 4, the team score is 3, and Quality is 3.5

#### Scenario: No bugs fixed
- **WHEN** a person fixed no bugs in the quarter and the team's escape score is 3
- **THEN** Quality is 3 and the payload marks the personal half not applicable

#### Scenario: Default bands
- **WHEN** the rules are at their defaults
- **THEN** the reopen-rate bands are ≤3% → 5, ≤7% → 4, ≤12% → 3, ≤20% → 2, above → 1, and the escape-rate bands are ≤5% → 5, ≤10% → 4, ≤20% → 3, ≤30% → 2, above → 1

### Requirement: Quality team scope
For the Quality pillar, a person's team SHALL be the person and everyone reporting to the same manager, and the team's bugs SHALL be those assigned to or fixed by one of them.

#### Scenario: Team bugs
- **WHEN** Person A and Person B report to the same manager and Person C reports to another
- **THEN** a production bug fixed by Person B counts in Person A's team escape rate and not in Person C's
