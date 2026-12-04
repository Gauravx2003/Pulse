# Spec Delta

## ADDED Requirements

### Requirement: Commit days from TFS
The system SHALL count a person's Git activity for active and code-only days from the commits synced from TFS, one commit day per author per calendar day of the commit's author date, alongside any other connected Git source.

#### Scenario: Code-only day from TFS
- **WHEN** a person has TFS commits on a working day and no worklog that day
- **THEN** the day is marked code-only and a "Log time" prompt is shown

### Requirement: Merge commits excluded
The system SHALL NOT count a commit whose message starts with `Merge` or `Merged PR` as Git activity for anyone.

#### Scenario: Completing someone else's PR
- **WHEN** a person's only commit of the day is the merge commit created by completing another person's pull request
- **THEN** that day has no Git activity for them

### Requirement: Issue keys from branch names
The system SHALL attach to a commit day the Jira issue keys found in its commit messages and in the names of the branches those commits were pushed to.

#### Scenario: Key only in the branch
- **WHEN** a commit message has no Jira key but it was pushed to `feature/ABC-123-export`
- **THEN** the commit day lists ABC-123 as evidence

### Requirement: Alias e-mails count for the person
The system SHALL count commits authored under any approved e-mail alias of a person as that person's Git activity, from the next read after the alias is approved, including commits synced before the approval.

#### Scenario: Alias approved after the sync
- **WHEN** commits under a personal address were synced last week and the address is approved as an alias today
- **THEN** those days count as active days for the person from the next read
