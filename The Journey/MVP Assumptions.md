1 Million Clients total
Average: 30% client base with 1-5 transactions per day
Peak: client usage 10-20 transactions per client (pay day)


Phase 1.
Lets build a monolith modularised solution one service that will serve aggregation api traffic and be a worker that 
consumes transaction events for persistence to the database.

Why this approach? We are not happy with the worker and the API having to share the same database managing data access 
object between the two may become a pain an option is to have the worker to transformation and send create/update 
requests to the api but we will address this later.


Future things to address:
1. Super important, add covering index, but we want to analyse performance first before doing this.
2. Consider keeping cache of customer last seen unprocessed transaction id/date that we invalidate once transaction is 
processed, this will allow us to let the client know if their data is outdated and by how many days.
2. How do we handle duplicates? consider exact vs duplicate id with different monetary entries. How do we tie this in 
with recon? Should conflict be based on transaction id only or should we also consider source system and reference even 
though transaction id is different?
3. How do we handle correction?
4. File processing, we will start off by reading a whole file in one short to simplify things, but we need to think about
the file size and how we ensure we can read in parts. e.g. if csv we probably need to have a file size limit and think 
of batch of files for one upload some file name pattern that helps identify a batch. parquet would be ideal as we can 
store a lot of data in one file and we can still query the file in parts. Favour is for parquet to save on storage cost 
but will have to consider read speeds, parquet read speed advantage is usually due to not having to read all columns, 
might be more expensive than CSV with requiring a full row of data. Still storage saving might be worth it?
5. Transaction Figerprint may lead to issues when we extend the transaction schema, fingerprints may have mismatches or 
misleading matches.
6. For bad transactions need to think about including a source identifier in the headers, this will allow consumers to 
filter by their identifier ensuring noone reads updates they are not interested in. Should also think about if we want 
to return updates in general so the source knows if events have been processed or not.
7. Reader vs Writer instance
8. review worker error handling: The worker retries a failed batch forever, even when the failure is caused by bad data 
or a bug rather than an outage, so one bad batch can stall its partition indefinitely.
9. Scaling file ingestion (not addressing for now): the transaction-files topic has exactly one partition, and the
worker refuses to start if it has more, so a single consumer takes every file event in order. Several worker
instances can run safely (see leader election in the file ingestion decisions), but only the leader processes files,
one at a time, so file throughput doesn't grow with instances. Kafka can't remove partitions, so a topic created with
more has to be deleted and recreated. Processing files in parallel would need per-file (or per-partition) ownership
instead of a single leader, and partitions added back.
10. There is no filename checks to ensure file uploads are unique for easier audit trail. At the time of this comment 
    I decided this was not as import because file metadata includes when it was uploaded. Now I'm thinking I should also
    have audit of who uploaded the file.

Aggregation API decisions:
1. Data access stays on plain JDBC (NamedParameterJdbcTemplate) rather than JPA entity models. Aggregates are grouped
projections, not entities, so JPA would need the Criteria API or native queries for dynamic GROUP BY anyway. Ingestion
also depends on INSERT ... ON CONFLICT DO NOTHING with per-row counts, which JPA can't express. Dynamic SQL is kept
safe by building it only from the Dimension enum's fixed fragments, with every caller value as a bind parameter. If
the SQL surface grows (more tables, joins, rollups), reconsider jOOQ for type-safe SQL generated from the Flyway schema.
2. Aggregation is per customer only and computed at query time, using the (customer_id, transaction_timestamp) index.
Platform-wide aggregation at our volume (~1.5M/day, ~20M on payday) would need rollup tables maintained on ingestion.
3. Currency is always a grouping dimension; we never sum across currencies and don't do FX conversion.
4. Reversals are counted as their own transactions by direction; they aren't netted against the original. Revisit
together with corrections (item 3 above).
5. Day/month/year buckets are evaluated in a caller-supplied IANA time zone, default Africa/Johannesburg.
6. Aggregation queries are POST /api/v1/transactions/aggregates/query with the customer id and account numbers in
the body, not the URL. TLS protects the URL in transit, but URLs are written to gateway/proxy access logs, traces and
browser history, outside our data controls (POPIA). Responses are Cache-Control: no-store. The HTTP QUERY method
(GET with a body) would fit better once it's standardised and supported.
7. Future: once authentication exists, customer-facing callers should not send customerId at all. It should come from
the authenticated token, which also stops one customer querying another. Only staff/service callers with an explicit
permission may name a customer.
8. Future: filter by opaque account references instead of raw account numbers. This needs an account reference
mapping, and request bodies must never be logged.

Ingestion worker decisions:
1. Source events are the source records as JSON with snake_case fields, keyed by customer_id so one customer's events
stay ordered on one partition. The worker only renames fields and tidies values; the API alone validates, so the two
can never disagree about what's valid.
2. Each event ends up stored or on the bad-transactions topic (with the reason and the original event) before its
offset is committed. Bad transactions (INVALID, CONFLICT) don't block the partition.
3. Infrastructure failures (API down, 5xx, Kafka unavailable) retry the whole poll with backoff, forever. A long
outage blocks consumption, and lag grows instead of transactions being dropped. Alert on consumer lag.
4. Delivery to bad-transactions is at least once; repeats can be recognised by source topic/partition/offset.
5. The system owns its topics, so the ingestion worker defines and creates them on startup (partitions, replication,
min ISR, retention), and the broker's auto-creation is off. Partitions start at 6 for transaction-events (the cap
on consumer parallelism, sized above peak ~20M/day) and can only grow. Growing them remaps keys, so do it in a quiet
period. A platform team with its own topic provisioning (e.g. Terraform or a GitOps operator) would replace this,
with the worker only verifying.
6. Future: a replay path for fixed bad transactions, and reconciliation of source totals against stored totals
(today done by hand against the generator's summary).

File ingestion decisions:
1. Files are ingested by the worker itself, not a separate service: a separate file processor needed to learn from
Kafka offsets when the worker had processed a file's records, which tied its database to Kafka. In the worker, file
records go straight to the API and each outcome is known at once. The worker has two contracts: transaction events
(failures to the bad-transactions topic, no feedback, success assumed) and files (failures to the file's
bad-transactions file, plus a file outcome event).
2. A file is announced by a file event (fileId + s3 location + optional metadata) on transaction-files. It's streamed
from S3, so file size is bounded by API throughput, not memory (addresses item 4 of the future things to address:
files are read in parts).
3. File metadata, state and progress live in the worker's own schema (file_ingestion). The database is agnostic of
Kafka: no topics, partitions or offsets are stored (where a file event sat is logged). File events are acknowledged
as soon as they're recorded; files are processed one at a time, oldest first (enforced by a unique index).
4. Each API batch is a checkpoint: its failed records and the checkpoint after it are saved in one transaction. After
a crash the file resumes after its last checkpoint, re-sending at most one batch, which is idempotent. Only one
instance processes files, through leader election (decision 13).
5. transaction-file-outcomes carries an event only when a file reaches a final state (COMPLETED, REJECTED, FAILED,
CANCELLED), written through a transactional outbox so state change and event can't disagree.
6. Cancelling is a file event with "action": "CANCEL"; a file being processed stops at its next checkpoint. Records
already sent stay stored, and no bad-transactions file is written.
7. The bad-transactions file uses the input's own format and columns, plus why each record failed, so it can be
corrected and resubmitted as a new file (new file id). It's only written when something failed.
8. Future: resubmitting a corrected bad file creates a new file with no link to the original; a field such as
resubmissionOf would close the loop.
9. Future: provenance (file id, record number) isn't stored with the transaction in the API's database yet, which the
traceability requirement will need.
10. Locally, S3 is Adobe S3Mock; the worker works against AWS S3 or any S3-compatible store via S3_ENDPOINT.
11. The worker's file tracking uses JPA (Spring Data JPA, Hibernate), while the API stays on plain JDBC (see the
aggregation decisions): the worker's data is a few entities changed one at a time, a good fit for JPA, whereas the
API's reads are aggregations and its writes need INSERT ... ON CONFLICT. State rules live on the TrackedFile entity,
and optimistic locking (a version column) keeps a change based on a stale read, such as a checkpoint racing a cancel
request, from overwriting a newer one: the later change fails and is retried. Flyway owns the schema; Hibernate only
validates it.
12. A file's failed records are staged in the database rather than written straight to its bad-transactions file: S3
objects can't be appended to, local memory or disk doesn't survive a restart, and the failures must be saved in the
same transaction as the checkpoint so a resumed file loses none and repeats none. (S3 multipart upload was
considered: its 5 MB minimum part size means failures still need durable buffering between parts.) The rows stay
queryable for 30 days after the file finishes, then are purged; the bad-transactions file is the permanent copy.
13. Leader election for file processing: a lease in file_ingestion.file_processing_leader. Every instance runs the
same heartbeat (renew interval, default 10s): the leader renews its lease, others take it over once it has expired
(lease duration, default 30s), so a crashed or stalled leader is replaced within a lease. Expiry is decided by the
database's clock in one atomic upsert, so instance clocks don't matter. Leadership is independent of which instance
consumes file events (any instance records them). Only the leader starts or resumes files; starting a file, every
checkpoint and every final state reached by processing check the lease in their own transaction (share-locking the
lease row, so it can't change hands mid-write), so an instance that lost leadership without noticing has its writes
refused and stops, and the new leader resumes the file from its last checkpoint. Locally, an instance also stops
counting itself leader when its lease would have expired since its last successful renewal. A leader releases its
lease on shutdown. The lease is about worker instances, not Kafka, so the database stays agnostic of Kafka.


## AWS deployment decisions (PoC)

1. ECS on Fargate (ARM64) for the API and the worker: no servers and no cluster fee (EKS's control plane alone is
~$73/month). The API scales on CPU and requests per task; the worker on its consumer lag (kafka-exporter's, which the
collector also publishes to CloudWatch for the scaling alarms), up to 6 tasks (the transaction-events partitions). File processing is unaffected by the number of workers (leader election).
2. Kafka stays, self-hosted: one KRaft broker (the local image and settings) on a t4g.small EC2 instance, with its
topics on a separate EBS volume that survives instance replacement. The AWS free plan doesn't offer MSK. Once both
brokers have to be self-hosted they cost the same (a small instance), so RabbitMQ's only remaining advantage is lower
memory, while it lacks what the design relies on (replay windows, the compacted file outcomes topic, per-key
ordering) and would mean rewriting the messaging code. SQS/SNS loses the same features. One broker means no
replication (topics have one replica) and downtime while the instance is replaced or recovered (EC2 auto-recovery
on hardware failure); production would use MSK or a three-broker cluster.
3. Observability: Amazon Managed Service for Prometheus runs the same alert rules (alerts.yml) and its alert manager
emails through SNS. One small collector task (ADOT, with kafka-exporter and blackbox-exporter) does what
Prometheus's scraping does locally. Grafana is self-hosted (the free plan doesn't offer Amazon Managed Grafana): an
ECS task with the same dashboard, reading Managed Prometheus with its task role, behind the load balancer at
/grafana. It keeps no state; data sources and dashboards are provisioned from files on every start. Logs go to
CloudWatch (7 days).
4. Cost trade-offs, not production choices: tasks in public subnets with public IPs (no NAT gateway, ~$33/month),
accepting nothing from the internet; single-AZ RDS on db.t4g.micro; the load balancer limited to allowed_cidrs,
and plain HTTP unless a domain is configured (then HTTPS with a free ACM certificate, requested in the bootstrap so
it outlives the stack; DNS stays at the user's provider, so its two records are added by hand once); Kafka traffic is plaintext inside the VPC; no Container Insights.
5. The database password is generated by Terraform and kept only in SSM Parameter Store (write-only arguments, never
in the Terraform state); the worker reaches S3 through its task role, with no access keys. Grafana's admin password is
generated the same way.
6. Always on, the stack costs roughly $150-160/month, so it is meant to be deployed for
demos and tests and torn down afterwards; an AWS Budget emails at 50%, 80% and 100% of monthly_budget_usd.
7. CI builds, Terraform deploys, both in GitHub Actions, tied together by release tags: a release tag (SemVer, a
patch bump per merge unless the PR is labelled release:minor or release:major) names one image of each service, and
both carry it in ECR. A merge to main builds only the changed services and re-tags the unchanged ones' previous
images (same manifest, no rebuild), then publishes the GitHub release. A PR builds both as v<next>-pr.<number> under
a draft release, deleted when the PR closes; drafts are deployable, with the same approval, to the single
environment. The deploy workflow plans, waits for a reviewer's approval (the "aws" environment) and applies
exactly the approved plan, for a release run by hand or when infra/, the alert rules or the dashboards change. Releases are deployed deliberately. Roles are
assumed through OIDC (no stored keys): the images role from this repository's main branch and its pull requests
(not forks), the terraform role from main or the aws environment. The terraform
role has administrator access (the stack creates IAM roles, networking, EC2, RDS); production would scope it down.
State and saved plans are in a private S3 bucket, never workflow artifacts, which anyone can download from a public
repository; the email and allowed IPs are secrets and sensitive in Terraform, so public plans hide them. The
bootstrap (image repositories, state bucket, roles) is applied locally once and keeps local state: it's what lets
CI in at all.
The load balancer stays limited to allowed IPs; for when yours changes, an SSM port-forwarding tunnel through the
Kafka host reaches its private address (app_tunnel_command), signed in with AWS credentials. Chosen over AWS Client
VPN (about $70+ a month), a script that rewrites the allowed IPs (a redeploy or drift outside Terraform on every
change), and opening the load balancer to everyone (the login protects the app, but it's a demo with test data and
Keycloak's and Grafana's own sign-in pages would face the internet too).

## Configuration decisions

1. Every setting a service uses is baked into its `application.yml` (what's the same everywhere), or set per
environment: in its `application-local.yml` (profile `local`: local runs and tests, overridable with environment
variables) or in `config-repo/` (profile `aws`), served by a Spring Cloud Config Server from the repository's main
branch. Nothing else: the ECS task definitions only say how to reach the config server and pass the secrets, because
other environment variables would silently override config-repo.
2. Read at startup only: a change applies when the service restarts. Live refresh was left out; most settings
(connections, topics, schedules) can't change in a running service anyway, and a restart is explicit.
3. Without the config server a service fails to start (after about 2 minutes of retries) rather than run without its
settings.
4. Values that come from the Terraform stack (the database host, the bucket, URLs) are copied into config-repo as
they are, so the repository shows exactly what runs. The deploy workflow warns when they drift from the stack (e.g.
after a rebuild). The repository is public, so they're visible (including the AWS account ID in the bucket name);
nothing there is a secret.
5. Secrets stay out of config-repo (SSM on AWS, Docker Compose secrets locally), to be revisited.
6. The config server reads the public repository without credentials and has no authentication of its own: it's
reachable only inside the VPC and serves nothing secret. It runs as Fargate's smallest task, without autoscaling.
7. Only the AWS deployment uses it; the local Docker Compose stack runs on profile `local` with its environment
settings.

## Secrets decisions

1. Secrets stay in SSM Parameter Store (SecureString), generated by Terraform with write-only arguments (never in the
state) and passed by ECS to each task at start; locally, Docker Compose secret files. They're not served by the config
server: the repository is public, and encrypted values (`{cipher}`) would add a key to manage.
2. One database user per service, named like the schema it owns, with no access to the others' schemas; the API's
table moved from `public` into its own schema (`aggregation`). The master user is for administration and `db-setup`
only. In production the services would also get separate databases (or instances).
3. Users, schemas and passwords are set by one idempotent psql script (`postgres/setup/`), run locally by a Compose
service and on AWS by a one-off ECS task the apply runs before deploying the services. Not by Terraform's postgresql
provider: the database isn't reachable from where Terraform runs.
4. Rotation is by version (`secret_versions`), then a restart of the service: a new password applies when the
service starts. No zero-downtime rotation (two users per service, alternating), which a production system would want.
5. Not Secrets Manager: it costs per secret, and its managed RDS rotation would still need the services restarted to
pick a new password up. Not IAM database authentication: Keycloak doesn't support it.
6. One ECS execution role reads every secret; each task definition references only its own. Separate execution roles
per service would limit that further.
7. A workflow fails pull requests that put a secret value in the configuration (instead of a placeholder) or commit a
secret-looking string (gitleaks); GitHub's push protection is the first line.

## Demo UI and authentication decisions

1. A gateway (Spring Cloud Gateway, server MVC) is the only way in for users, locally and on AWS: it serves the UI,
signs users in and proxies the APIs. The API and the worker are only reachable inside the network (on AWS the load
balancer no longer routes to the API).
2. Login is Keycloak (OpenID Connect, authorization code with PKCE), self-hosted because the free plan has no
managed alternative that also runs locally. The realm, its client and two demo users (`demo`; `admin`, who sees
everyone's files) are imported from keycloak/ on first start, with their secrets from Compose secrets locally and SSM
on AWS. Later edits to the file aren't applied to an existing Keycloak.
3. The gateway is a backend for frontend: it keeps the users' tokens in their server-side session (Spring Session
JDBC, schema gateway, so instances share sessions) and the browser only gets an HttpOnly cookie, so no token is ever
in browser JavaScript. It relays the access token to the backends and drops the cookie. CSRF protection uses the SPA
pattern (XSRF-TOKEN cookie sent back as a header).
4. The worker checks the token again (its signature against Keycloak's keys, and its issuer), since it decides
ownership: each uploaded file records its uploader (the token's subject), users see only their own files, admins all;
someone else's file answers 404 so its existence isn't revealed. The API trusts the network for now: it has no
user-specific data yet, and its existing callers (the worker) have no user.
5. An upload is stored in S3 by the worker and recorded through the same intake as a file event (same validation,
queueing and re-queue rules), at once rather than through Kafka, so the user sees it immediately. The transaction-files
topic stays for other source systems. Uploads stream through the gateway (no multipart parsing there) and are limited
to 100 MB; larger files should go to S3 directly with a file event.
6. Browsers and services reach Keycloak by different names (public vs internal), so the gateway configures Keycloak's
endpoints individually instead of discovering them, and the worker validates the public issuer while fetching keys
internally. Keycloak's back channel answers on the internal name (KC_HOSTNAME_BACKCHANNEL_DYNAMIC).
7. The UI polls (every 2 s on a file's page until it ends, every 5 s on the list while a file is active) rather than
pushing updates: simple, and enough for a demo.
8. Future: show uploaders by name rather than by Keycloak user id in the admin's list; let users re-submit a corrected
bad-transactions file; sign the API's own calls once it has user-specific data.
