# Spec Delta

## ADDED Requirements

### Requirement: People and PODs views
Team utilization SHALL offer a People / PODs segmented switch beside the shared period selector. People SHALL be the default and SHALL keep its existing content, data and permissions unchanged. PODs SHALL show the POD utilization prototype (`work/pod-utilization`) for the same period. The choice SHALL be remembered for the session.

#### Scenario: People unchanged
- **WHEN** a manager opens Team utilization
- **THEN** the People view shows with the same title, KPIs, heatmap, people table and actions as before this change

#### Scenario: Switch to PODs
- **WHEN** a manager selects PODs
- **THEN** the POD overview shows for the same period, the title reads "PODs · <period>", and Set active sprint is hidden

#### Scenario: Back from POD detail
- **WHEN** a manager opens Logs from the POD overview and presses browser Back
- **THEN** the POD overview shows again

#### Scenario: Same access
- **WHEN** an Employee without team.view or all.view opens Team utilization
- **THEN** they get the no-access card, as before, and no PODs view
