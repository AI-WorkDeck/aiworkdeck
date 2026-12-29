# Account deletion registration (dev-board#2715, PR A)

PR A adds `AccountDeletionJob` (one row per account and instance, progress in
`checkpointJson`, no child table) and an explicit inventory in
`backend/src/main/resources/account-deletion-policies.json`. It does not call a new
handler from either deletion entry point, schedule work, count production data,
or expose a new endpoint. Existing account deletion and lock ordering are unchanged.

`account.deletion.execution-enabled` defaults to false. There is no executor in A,
so setting it true does not start deletion. Follow-up PRs must check this gate.
`AccountDeletionCountPlan` only returns the inventory and candidate identity/parent
fields for future read-only counting; these fields are **not ownership predicates**.
All counts are null / NOT_COUNTED_REQUIRES_VERIFIED_SCOPE. No SQL is generated or run.
Before actual counting, resolve original site/account/instance identity and verified
project ownership; ambiguous scope must remain unknown, not zero. Do not connect the
existing account-balance/self-healing paths to this plan.

The registry contains a separate decision and source for every entity, including
children without user IDs. `DeletionPolicyRegistryTest` scans production entity
classes and rejects missing tables, changed identity fields and changed parent links
(`*Id`/`*Key`/`*Scope`), unknown actions, and accounting actions without a review date. Add each new entity
explicitly; never add a catch-all rule to pass coverage. Four transcript
tables are not on master yet and must be registered when their PRs land:
`meeting_transcript_original` (#2850; A stays draft until then),
`project_transcript_vocabulary` and `project_transcript_consent` (#2857), and
`meeting_transcript_attempt` (#2864). All four are case content: they follow the verified
project's deletion/retention and are never deleted because one member closes an account.
The consent row stores user ids only; show a closed account as the deleted-user placeholder.

Accounting records are RESTRICT_ACCOUNTING with review date 2027-06-30; this is an
interim restriction, not a claimed statutory retention period. Law-firm billing
terms and extraction usage links are accounting records too.
SPLIT_CONTENT_AND_ACCOUNTING marks tables that are only partly accounting; the rule text
says which part stays. By column: `assistant_assignment_run`, `extraction_run`,
`mobile_transfer_request`, `lawfirm_timekeeper`. By row: time entries that reached a bill
(`billId` / `billNo`) and their audit stay, unbilled entries follow the normal rule.
**Known conflicts, not changed by PR A:** `AccountDeletionService` still deletes whole
`mobile_transfer_request` rows including the refund ledger, and
`ProjectService.PROJECT_SCOPED_ENTITIES` still deletes `ClientAgentSpend` / `ClientAgentHold`.
Generation/trial
records without accounting purpose remain DELETE_PERSONAL. Registry text is internal
policy documentation, not UI copy or a user-visible translated response.

Registration records contain no content or credentials. Backup expiry is unknown
until the deployment owner supplies evidence; null is deliberate. Q8 requires removing
identity mappings 30 days after the last covering backup expires. No expiry worker is
installed here. Persistent event uniqueness prevents duplicate registrations but is
not, by itself, an idempotent registration API or a completed deletion receipt.

Tests: `mvn -f backend/pom.xml test -Dtest=DeletionPolicyRegistryTest,AccountDeletionRegistrationTest`.
The dedicated CI workflow uses synthetic PostgreSQL 14 and checks its server version;
the ordinary local run uses H2 **file** reopen/schema-update and skips PG unless the
dedicated fixture flag is set. Never enable that flag against a real database.
