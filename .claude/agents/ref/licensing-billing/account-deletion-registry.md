# Account deletion registry (dev-board#2715)

`AccountDeletionJob` is one row per closed local account and instance, with progress in
`checkpointJson` and no child table. The explicit inventory is
`backend/src/main/resources/account-deletion-policies.json`. How a closure runs, what the executor
does and who may write to a matter without an owner: `account-closure.md`.

`AccountDeletionCountPlan` only returns the inventory and candidate identity/parent
fields for future read-only counting; these fields are **not ownership predicates**.
All counts are null / NOT_COUNTED_REQUIRES_VERIFIED_SCOPE. No SQL is generated or run.
Before actual counting, resolve original site/account/instance identity and verified
project ownership; ambiguous scope must remain unknown, not zero. Do not connect the
existing account-balance/self-healing paths to this plan.

The registry contains a separate decision and source for every entity, including
children without user IDs. `DeletionPolicyRegistryTest` scans production entity
classes and rejects missing tables, changed identity fields and changed parent links
(`*Id`/`*Uid`/`*Key`/`*Scope`), unknown actions, accounting actions without a review date, and
any review date that is not a real ISO date. Identity fields include names, contact details, IP
addresses, devices and credentials (tokens, secrets, passcodes), not only user ids. Add each new entity
explicitly; never add a catch-all rule to pass coverage.

`meeting_transcript_attempt`, like `meeting_transcript_original` (#2850),
`project_transcript_vocabulary` and `project_transcript_consent` (#2857), is case content: these follow the verified project's deletion/retention and are never
deleted because one member closes an account.
Wherever a recording is deleted, its originals and attempts go first in the same transaction; wherever it is kept, they are kept too.
The consent row stores user ids only; show a closed account as the deleted-user placeholder.

`tencent_meeting_deletion` (#2873) holds only a user id, a meeting's record number and a time, so that a deleted
recording is not imported again. It is personal and goes with the person's rows (`AccountPersonalData`).
Plugin folders of a project come in two forms: `<plugin>/u7/p12` and `tencent-meeting/users/7/projects/12`.
`ProjectService.sortPluginFiles` has to know both, or the second is taken for somebody else's and kept for review.

REVOKE_PERSONAL_ACCESS covers share links, project and chat invitations, memberships and
committee appointments: closure ends the closing person's own access and leaves everyone
else's row alone. SPLIT_ORDINARY_AND_SAFETY covers feedback: system review cases keep
their existing retention, ordinary feedback loses its personal data (`AccountLeftoverData`).

Accounting records are RESTRICT_ACCOUNTING with review date 2027-06-30; this is an
interim restriction, not a claimed statutory retention period. Law-firm billing
terms and extraction usage links are accounting records too.
SPLIT_CONTENT_AND_ACCOUNTING marks tables that are only partly accounting; the rule text
says which part stays. By column: `assistant_assignment_run`, `extraction_run`,
`mobile_transfer_request`, `lawfirm_timekeeper`. By row: time entries that reached a bill
(`billId` / `billNo`) and their audit stay, unbilled entries follow the normal rule.
`mobile_transfer_request` rows are never deleted whole: they carry the refund ledger.
Deleting a case follows the same split (dev-board#3020): content goes, accounting stays;
what stays and why is in `ProjectDeletionRetention`.
Generation/trial
records without accounting purpose remain DELETE_PERSONAL. Registry text is internal
policy documentation, not UI copy or a user-visible translated response.

Registration records contain no content or credentials. Backup expiry is unknown
until the deployment owner supplies evidence; null is deliberate. Q8 requires removing
identity mappings 30 days after the last covering backup expires. No expiry worker is
installed here. Uniqueness covers site, instance, event and local account, because one
website account can be bound to several local accounts; `userId` is therefore required. It is
not, by itself, an idempotent registration API or a completed deletion receipt.

Tests: `mvn -f backend/pom.xml test -Dtest=DeletionPolicyRegistryTest,AccountDeletionRegistrationTest`.
The dedicated CI workflow uses synthetic PostgreSQL 14 and checks its server version;
both start from an existing database without the table, then update and restart. The ordinary
local run uses an H2 **file** with the desktop URL options and skips PG unless the
dedicated fixture flag is set. Never enable that flag against a real database.
