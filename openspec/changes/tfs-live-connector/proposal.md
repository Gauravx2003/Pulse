# Proposal

## Why

Pull requests and Git activity in Pulse still come from seed data. The Integrations spec lists the Microsoft TFS / Azure DevOps Server tile as "seeded data only". The team's code, reviews and builds live on an on-prem Azure DevOps Server 2020 (an internal `https` host on port 8443, self-signed certificate). A read-only PAT has been checked against it on 2026-12-04: projects, repositories, pull requests, threads, reviewers, policy evaluations, commits and identities all answer 200.

Mapping a two-week sample of the live data (54 PRs, 749 commits, 5 repositories) against the `pull_requests`, `pr_reviews`, `pr_comments` and `commit_days` tables found three things:
- **Almost every field is available**, but some come from different places than the seed assumed:
  - build result from branch-policy evaluations
  - work item from the Jira key in the title
  - people from the identities API
- **One field has no REST source**: lines changed. Server 2020 reports only the list of changed files.
- **The team's habits don't match the shipped PR standard defaults**:
  - 0 of 54 titles follow `KEY type(scope): summary`
  - 2 of 54 descriptions use the Summary template
  - the TFS policy requires 1 approval, not 2
  - only 1 human review comment was found across 54 PRs

Turned on with today's defaults, the PR pages would show almost everyone failing, which reads as broken data. This change connects TFS live and adapts the launch defaults so the first live numbers are believable.

## What Changes

**TFS live connector** (`backend/modules/connectors/tfs/`, a `LiveConnector`)
- **Config:** collection URL (e.g. `https://tfs.example.local:8443/Collection`), project name, and the repositories to sync (all by default).
- **Auth:** the PAT as the secret, sent as Basic auth with an empty user name. Every call is pinned to `api-version=6.0`.
- **Connection test:** `GET _apis/connectionData` and `GET {project}/_apis/git/repositories`.
- **Reads, all GET:**
  - pull requests (all statuses) with reviewers, threads, iterations and changes
  - policy evaluations
  - commits and pushes per repository
  - identities, used to resolve people
- **Incremental by cursor:** PRs created or closed since the cursor, plus PRs still active. Commits are read from the cursor date.
- **Schedule:** synced every 15 minutes by the existing scheduled live sync. Service hooks are left for later.

**Mapping decisions**
- **Work item key:** the first Jira key found in the title, then the description, then the source branch. TFS work-item links and TFS work items are ignored.
- **Build passed:** read from `Build` policy evaluations (approved, rejected, other).
  - A PR whose target branch has no build policy gets **N/A**, which is left out of the score and never Pending.
- **Drafts:** a new `is_draft` flag. Drafts are listed but left out of all scoring until they are published.
- **Reviewers:** group reviewers (`isContainer`) are filtered out. The TFS vote maps one-to-one to the existing vote values. `reviewed_at` comes from the vote-update system thread.
- **Lines changed:** Pulse diffs each changed file between the base and the PR head itself (text files only, up to 100 files).
  - Over the cap, a PR is sized by file count and marked **approximate**.
  - An approximate PR is judged on file count for the size check, and the PR detail says so.
- **Comments:** human comments only. System threads are used for timing and nothing else.
- **People:**
  - PR authors and reviewers are matched by the identity's `Mail`.
  - Commit authors are matched by commit email.
  - Both go through `external_accounts`.

**Commits and identity**
- **Merge commits** (message starting `Merge` or `Merged PR`) are excluded from `commit_days`.
- **Branch names** from `/pushes` add Jira keys to `commit_days.issue_keys`.
- **Email aliases:** one person can have several emails, such as a work address and a personal Git address.
  - People-admin holders (HR) add and remove aliases.
  - An employee can propose an alias for their own account, which HR approves or rejects.
  - An approved alias links that email's commits to the person from the next read.

**PR standard: adapted launch defaults (Rules)**
- **Title pattern default:** accept `Product ver | KEY | Area | summary`. The Jira key is the one required part.
- **Min approvals default:** 1.
- **Description template:** the required headings become a Rules setting. The default accepts `Summary` **or** `Problem`. "How it was tested" and "Risk / rollback" are not required by default.
- **Minimum sample (new Rule):** one threshold, default **10**, editable in Rules.
  - The comment-quality mix shows **"Not enough data"** below 10 human comments written.
  - The rubber-stamp figure shows it below 10 reviews given, so silent approvers are still caught.

**TLS**
- **Private CA certificate:** a live connector can trust an Admin-provided PEM certificate, configured by path, without disabling verification. The TFS server's self-signed certificate is the first use. Host-name checks stay on: the live certificate lists both the short host name and the FQDN as subject alternative names.

## Out of scope

- TFS service hooks (webhooks). The generic receiver exists, but TFS doesn't implement it here.
- TFS work items, boards and test cases. Jira stays the source of truth for work.
- Write calls of any kind: no PR comments, votes or status posts from Pulse.
- Changing the spec's PR standard itself beyond what is needed to make the description headings configurable and to add "Not enough data". Other defaults move through Rules only.
- Azure DevOps Services (cloud) and OAuth.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `admin/integrations-connectors`:
  - TFS / Azure DevOps Server live connector, authentication, connection test and configuration
  - trusting a private CA certificate per connector
  - matching TFS identities and commit emails
  - email aliases with HR approval and employee proposals
- `work/pull-requests`:
  - TFS source badge and deep link
  - drafts left out of scoring
  - build N/A when no build policy applies
  - approximate size
  - configurable description headings
  - "Not enough data" below a minimum sample: comments written for the comment mix, reviews given for rubber-stamp
- `work/effort-extra-mile`:
  - commit days from TFS
  - merge commits excluded
  - branch names as issue-key evidence
  - alias emails counted for the person

## Impact

- **Connectors:** new `backend/modules/connectors/tfs/` (`TfsConnector`, `TfsMapper`, `PrSizer`), registered by the connectors module. Live-fixture routes and anonymized fixtures go under `backend/src/test/resources/live-fixtures/tfs/`.
- **Platform live** (`backend/src/main/java/com/pulse/platform/live/`): `GuardedHttp` accepts per-connector trust options (a PEM path) and keeps `verifyHost` on.
- **Database:** two additive migrations:
  - **platform** `V196`: the `person_email_aliases` table (alias, status proposed, approved or rejected, who proposed and decided), and e-mail matching in `external_accounts` that also checks approved aliases
  - **work** `V399`, renumbered at apply if needed:
    - `pull_requests`: `is_draft`, `size_approximate`, `build_state` (`passed`, `failed`, `pending`, `na`), `author_account_id`, `source_branch`, `target_branch`
    - `pr_reviews.reviewer_account_id`, `pr_comments.author_account_id`, `commit_days.account_id`
    - views that resolve these account ids through `external_accounts`
- **Calc:** `PrStandard` (drafts, build N/A, approximate size, description headings, minimum sample), `RuleCatalogue` (new defaults, `prDescHeadings` and `prMinSample`), and the `commit_days` writers.
- **Integrations module:** the TFS tile becomes live (configuration form, test, sync), plus an alias panel. People/profile gets "propose an email alias".
- **Frontend:** the PR views (draft badge, N/A build, "approximate" size, "Not enough data"), the Integrations TFS tile, and the alias admin screen and employee proposal.
- **External systems:** read-only GET calls every 15 minutes to the TFS host on the LAN, roughly 2 calls per changed file per new or updated PR for sizing. A sample week has about 27 PRs.
- **Configuration and docs:**
  - `live.tls.trust.<tool>` (PEM path)
  - `docs/live-connectors.md` gets a TFS runbook (PAT scopes Code: Read, Build: Read, Identity: Read; installing the certificate; the alias workflow)
- **Privacy:** fixtures and docs use anonymized data only. No real names, emails or hosts from the live server go into the repository beyond the configured example URL.
