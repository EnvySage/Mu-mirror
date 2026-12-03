# Agent v2 rollout: Java and database procedure

This page complements the [Python and evaluation runbook](../../Mu-mirror-AI/docs/agent-v2-rollout.md). It documents the existing backend release path; it does not authorize production deployment or database changes.

## Database preparation

The SQL lives in this repository:

- `src/main/resources/db/migration-v3-record-ai-authorization.sql` adds the record authorization boundary used by the views.
- `src/main/resources/db/migration-v4-mirror-archive-lineage.sql` through `migration-v10-daily-memory.sql` are the current growth redesign sequence.
- `src/main/resources/db/migration-v11-agent-v2.sql` creates the `mirror_ai` security-barrier views and Java run/command-receipt tables after that sequence.
- `deploy/agent-reader-role.sql` grants SELECT on the available views, including `ledger_cashflows`, `glossary_term_history` and `chat_memory_history` when present.

Before the first migration, use an approved test database and take a restorable backup. Example commands from this checkout:

```bash
pg_dump "$MIRROR_DB_ADMIN_DSN" --format=custom --file="$BACKUP_PATH"
psql "$MIRROR_DB_ADMIN_DSN" -v ON_ERROR_STOP=1 -f src/main/resources/db/migration-v3-record-ai-authorization.sql
psql "$MIRROR_DB_ADMIN_DSN" -v ON_ERROR_STOP=1 -f src/main/resources/db/migration-v4-mirror-archive-lineage.sql
# Apply migrations v5 through v10 in order, then:
psql "$MIRROR_DB_ADMIN_DSN" -v ON_ERROR_STOP=1 -f src/main/resources/db/migration-v11-agent-v2.sql
```

Provision a dedicated login role and its password with the secret manager, then run:

```bash
psql "$MIRROR_DB_ADMIN_DSN" -v ON_ERROR_STOP=1 -v reader_role=mirror_ai_reader -f deploy/agent-reader-role.sql
```

The role script revokes inherited memberships and broad schema/table/sequence grants for that role. Use a dedicated account. Verify the app's actual PostgreSQL major version in a test environment, view definitions and grants, the no-DML boundary, and successful/denied reads before release. The November local acceptance used an isolated PostgreSQL and a test model. It does not replace the target deployment checks. The destructive fixture at the Python test path is synthetic-only and must never be applied to an application database.

The existing `deploy/backend-release.sh` backs up the database before replaying the configured migrations. A first V22/V23 release stops the previous backend before applying the two migrations in one transaction. V24 and V25 follow in separate transactions. The health probe can roll back to an application artifact that supports V23 while retaining the schema and user data.

## Graph-only release order

1. Prepare the database read-only role and views, then enable `MIRROR_AI_AGENT_ENABLED=true` on the existing Python release. Inject `MIRROR_AI_READ_DSN` and the matching `MIRROR_AGENT_INTERNAL_TOKEN`. Configure Java `MIRROR_AI_AGENT_ADDRESS` to reach 10004. The shared inference endpoint on 10003 continues to serve classification, embedding and summaries.
2. Verify both gRPC endpoints and the read-only role. Run streaming chat, same-request replay, prior-session history and action-card confirmation against a test account. Inspect `agent_runs.engine=graph_v2` and `mode=live` for the new requests and check Graph concurrency and latency.
3. Deploy Java before the Python release that removes the legacy planning RPCs. During cutover, the previous Python version already supports Graph. Java now selects Graph for each new run. Old terminal runs can still be replayed.
4. For diary splitting and per-segment index selection, verify V18. This release defaults `MIRROR_RECORD_SELECTIVE_INDEX_ENABLED` to true; check that the target environment has no false override. Existing pending cards created with a different policy can be prepared again from their original text. Confirmed entries retain their policy and reviewed content.
5. For personal statements and diary-source lineage, verify V22 and V23, then validate the two additional views with the reader role. Keep `MIRROR_DIARY_RECALL_POLICY=baseline` for the general Agent instance until the isolated evidence trial meets the quality gates.
6. For first-time growth setup and the daily checklist, verify V24 and V25 on the target database. PostgreSQL must provide `vector` and `btree_gist`. Checklist reads use the named Java endpoint and its scoped grant.

## Rollback

Switch the Agent to `MIRROR_DIARY_RECALL_POLICY=baseline` to revert the diary retrieval strategy. After V23, both the automatic and manual backend rollback paths require a V23-compatible target. Keep PostgreSQL migrations, saved user data, terminal runs and usage receipts in place.
