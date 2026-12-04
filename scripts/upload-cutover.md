# Legacy upload cutover

This local entrypoint uses the existing environment file and packaged application dependencies. It does not start HTTP, MQ consumers, scheduled cleanup, or model clients. Apply the V5 database migration before running it.

1. Run `./scripts/upload-cutover.ps1` to inventory current `upload:chunked:*` keys. Keep its timestamped JSON output as evidence. Inventory verifies completed receipts against MySQL; unfinished object verification happens during apply.
2. Stop legacy upload admission and fully drain every old chunk PUT and merge, including their external storage requests. Keep old processes stopped throughout cutover. The explicit `-OldWritersDrained` flag records this operator precondition; the command cannot prove that a remote legacy process has stopped.
3. Run `./scripts/upload-cutover.ps1 -Apply -OldWritersDrained`. Completed receipts require metadata identity, an existing owned media row, and a unique upload binding. Tombstones remain deleted. Unfinished sessions require live metadata and measured object length/SHA-256; all confirmed references enter MySQL in one transaction. Existing durable sessions are never overwritten.
4. Start the new upload service only after reviewing the final inventory and resolving every rejected entry. Re-running apply is safe after a crash or uncertain database acknowledgement. Successfully imported sessions keep the original metadata expiry and upload ID.

The command adopts verified legacy part keys after drain, so it creates no unregistered candidate object. It never deletes Redis keys or objects. Objects absent from trusted metadata remain untouched. A malformed, expired, conflicting, oversized, missing, or ambiguous record fails closed and needs operator investigation; do not infer ownership from names or hashes. The command scans at most 10,000 distinct legacy keys per run and exits before apply when that inventory bound is exceeded. Storage clients are created only for an apply containing unfinished sessions.

Use the existing `-EnvFile`, `-Jar`, and `-JavaHome` parameters for an isolated validation environment. Never place real credentials in command arguments or captured output.

## Cleanup retry

Run `./scripts/upload-cleanup-retry.ps1 -UploadId <uuid>` to reset exhausted, unadopted, unfinished resource budgets. This only schedules another automatic cleanup cycle; it does not reopen the upload or settle an unknown remote write. If the service uses a lower `frameread.upload.max-attempts`, pass that same value with `-MaxAttempts` (1 through 5, default 5). The entrypoint uses the same environment, jar and Java options as cutover. Run these scripts with PowerShell 7, matching the project environment loader.

## Local validation evidence

On 2026-11-21, the packaged command completed inventory at `12:43:13Z` and empty apply at `12:43:38Z`: both reported `legacyKeys=0`, `metadataSnapshots=0`, `rejected=0`, and `redisModified=false`. This supersedes the earlier alignment snapshot; no real legacy object migration was needed in this local environment.

`LegacyUploadCutoverMysqlIntegrationTest` passed 7 tests against local MySQL 8 with V5 applied, followed by successful Maven package. It covers tombstone-safe receipt backfill, wrong owner and conflicting binding rejection, measured part import and unchanged replay, interrupted verification and retry, oversized parts, upload uniqueness across media, and expired metadata. Object reads in these tests use a controlled substitute; they do not claim a nonempty real-MinIO migration. Logs are local evidence under `tmp/s2-verification/legacy-cutover-{package,inventory,apply}.log`.
