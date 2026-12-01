[< Back](../README.md)
---

## Maintenance

### Common gradle tasks 

To list project dependencies, run:

```
./gradlew dependencies
```

To check for dependency updates, run:
```
./gradlew dependencyUpdates --warning-mode all
```

To run an OWASP dependency check, run:
```
./gradlew clean dependencyCheckAnalyze --info
```

To upgrade the gradle wrapper version, run:
```
./gradlew wrapper --gradle-version=<VERSION>
```

To automatically update project dependencies, run:
```
./gradlew useLatestVersions
```

#### Ktlint Gradle Tasks

To run Ktlint check:
```
./gradlew ktlintCheck
```

To run Ktlint format:
```
./gradlew ktlintFormat
```

To register pre-commit check to run Ktlint format:
```
./gradlew addKtlintFormatGitPreCommitHook 
```

...or to register pre-commit check to only run Ktlint check:
```
./gradlew addKtlintCheckGitPreCommitHook
```

### Date-based audit consolidations

`POST /internal/integration-test/{auditEventType}/consolidations?date=yyyy-MM-dd` (role
`ROLE_AUDIT_INTEGRATION_TEST`) consolidates one UTC day of audit events from Postgres into a
single Parquet file in S3. It returns 202 and runs in the background; there is no status
endpoint, so check the logs (`Starting`/`Completed`/`failed` messages). No daily
consolidation is scheduled yet. SQS ingestion, per-event S3 writes and Athena queries are
unchanged.

Configuration:
- `AUDIT_CONSOLIDATION_ENABLED` (default `false`): returns 503 while disabled.
- `AUDIT_CONSOLIDATION_ENABLED_TYPES` (default `STAFF`): other types return 400.
  `PERSON_ON_PROBATION` has no bucket yet, so enabling it fails startup.
- Files are written to the type's ingestion bucket (`aws.s3.auditBucketName` for `STAFF`,
  `aws.s3.prisonerAuditBucketName` for `PRISONER`) at
  `<type>/year=<year>/month=<month>/day=<day>/audit-events.parquet`.

Behaviour:
- Events are selected by occurrence time, UTC midnight inclusive to the next UTC midnight
  exclusive, in a repeatable-read snapshot, ordered by `(occurred, id)`.
- Rows are streamed (fetch size 1000) into a temporary Snappy Parquet file, uploaded in a
  single `PutObject`, then the temporary file is deleted. Source rows are not deleted.
- An empty day produces a valid empty file. Reruns overwrite that date's file.
- Each instance runs one consolidation at a time with one queued; a full queue returns
  503. Replicas are not coordinated. Failures are logged only; resubmit to retry.

`V1_7__add_audit_event_occurred_id_indexes.sql` adds the `(occurred, id)` indexes. The
Postgres version uses `CREATE INDEX CONCURRENTLY`, which needs
`spring.flyway.postgresql.transactional-lock: false` in `application.yml` so startup doesn't
hang; the H2 version uses a plain `CREATE INDEX`.

For LocalStack, create the bucket
(`aws --endpoint-url=http://localhost:4566 s3 mb s3://hmpps-audit-bucket`) and set
`AUDIT_CONSOLIDATION_ENABLED=true`. For a host-run application, also set
`AWS_ENDPOINT_URL_S3=http://localhost:4566`, `AWS_ACCESS_KEY_ID=dummy` and
`AWS_SECRET_ACCESS_KEY=dummy`.

### Consolidation integration test

Profiles: `dev` is for running locally; `aws-testing` is for the deployed dev and preprod
environments (set in `helm_deploy/values-dev.yaml` and `values-preprod.yaml`). `aws-testing`
enables consolidation for `STAFF` and `PRISONER` and loads `DevTestingController`
(`/internal/dev-testing`, role `ROLE_AUDIT_INTEGRATION_TEST`), which is not available in prod.

After each dev and preprod deployment, `dev_integration_tests`/`preprod_integration_tests` in
`pipeline.yml` run `environment_integration_test.yml` for `STAFF`, then `PRISONER`. There is
no prod integration test.

The endpoints only return a run ID or a status. Test data, S3 locations and errors are logged
(search the logs for the run ID), never returned, so a leaked token can't be used to read audit data.

1. `POST /consolidation/{type}/test-runs` sends 5 events through the audit queue, waits for them
   to be saved, starts the real consolidation job for their date and returns `202 {runId}`. The
   date (1900–1969, before any real data) is derived from the run ID, which is also the events'
   correlation ID. The file is written to `integration-tests/<type>/year=Y/month=M/day=D/`
   instead of the real folder.
2. `GET /consolidation/{type}/test-runs/{runId}` compares the consolidated file with the run's
   events and returns `{status}`: `PENDING`, `PASSED` or `FAILED`; 404 for an unknown run. The
   workflow polls up to 20 times, 10 seconds apart; consolidation in dev takes around 90 seconds.

Test events and consolidated test files are never deleted: Postgres and the S3 bucket (governance
mode) are both locked down.
