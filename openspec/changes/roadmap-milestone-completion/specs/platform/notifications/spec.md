## MODIFIED Requirements

### Requirement: Notification triggers
The system SHALL notify on: 360° review assigned or reminded; training assigned, check-in submitted, verified or needs work, checkpoint requested, assessment and final reviews, sign-off due, disagreement; mentor session logged, requested or blocked; visit planned, report due and feedback requested; low weekly pulse to the manager; attendance uploaded to managers; stale-work nudges; and road map events: a milestone proposed by the person or Done requested, to their current direct manager; and a milestone added by the manager, confirmed, marked Done or sent back, or a promotion target set, to the person. A road map notification SHALL name the person, the milestone title or target level and title only; a Done request's note and a send-back reason SHALL stay on the road map screen. No one SHALL be notified about their own action, and a road map event for a person with no current direct manager SHALL notify no manager.

#### Scenario: Low pulse
- **WHEN** an Employee answers mood 2 or workload 5
- **THEN** their manager gets a notification and a Do today item

#### Scenario: Milestone added by the manager
- **WHEN** a manager adds a milestone to a report's road map
- **THEN** the report gets "New milestone on your road map: <title>" that opens their road map

#### Scenario: Done requested
- **WHEN** an Employee requests Done on a milestone
- **THEN** their direct manager gets "<name> asks to mark a milestone done: <title>" that opens the Employee's road map, and the note is not in the text

#### Scenario: Sent back
- **WHEN** the manager sends a Done request back
- **THEN** the Employee gets "Milestone sent back: <title>" and the reason shows only on the road map
