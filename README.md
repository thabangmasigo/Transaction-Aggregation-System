# Transaction-Aggregation-System
A proof of concept for a transaction aggregation system

## Services

| Service | Port | Role |
|---|---|---|
| `transaction-aggregation-gateway` | 8000 (UI and APIs), 8001 (actuator) | The way in for users: the demo UI, sign-in with Keycloak, and the APIs proxied with the user's token. Sessions in its own `gateway` schema |
| `config-server` | 8888 (this machine only) | Serves `config-repo/`, the services' deployment settings (Spring Cloud Config Server). Used on AWS; locally it shows what AWS tasks receive (`curl localhost:8888/<service>/aws`) |
| `keycloak` | 8180 (this machine only) | Users and login (OpenID Connect): realm `transaction-aggregation` with the demo users |
| `transaction-aggregation-api` | 8080 (API), 8090 (actuator) | Stores transactions and serves aggregate queries |
| `transaction-aggregator-ingestion-worker` | 8081 (file API and actuator) | Ingests transactions into the API from three sources: transaction events on Kafka, files in S3 announced by file events, and files uploaded through its file API. Tracks files in its own `file_ingestion` schema |
| `postgres` | 5432 (this machine only) | Transaction storage (schema `aggregation`, only the API), file tracking (schema `file_ingestion`, only the worker) and the gateway's sessions (schema `gateway`); each service logs in as its own user, which owns only its schema (see [Database users](#database-users)) |
| `db-setup` | - | Runs once per `up`, before the services: creates the database users and schemas, and sets the users' passwords from `secrets/` (`postgres/setup/`) |
| `kafka` | 9092 (host), 29092 (in-network) | Transaction events (KRaft, single node) |
| `s3` | 9000 (host), 9090 (in-network) | S3-compatible store for local runs (Adobe S3Mock): input and bad-transactions files |

The services are Spring Boot 4.1 on Java 25; the gateway is Spring Boot 4.2 with Spring Cloud Gateway 2026.0, and its UI
React with TypeScript (Vite).

Test data: `transaction-generator/` generates synthetic transactions to a file, see its [README](transaction-generator/README.md).
To run a file through the pipeline, submit it as a file with the temporary `transaction-generator/submit_file.py`, or
publish its records as transaction events with `transaction-generator/publish_to_kafka.py` (see
[Ingestion worker](#ingestion-worker)).

## Running

```sh
scripts/init-secrets.sh        # once, and again after pulling new secrets: creates missing ones with random values
docker compose up -d --build
```

### Demo UI

Open **http://localhost:8000** and sign in as `demo` (password: `cat secrets/demo_user_password`), or as `admin`
(`secrets/demo_admin_password`), who sees every user's files.

- **Files**: your uploads, newest first, with their status and progress; refreshes while any is still going.
- **Upload**: drop a `.csv` or `.jsonl` file (e.g. from `transaction-generator/`), optionally with its source system,
  business date and expected record count (which shows progress in percent). It's queued at once and processed in
  turn, like a file announced by a file event.
- **A file's page**: live status and progress (records sent, stored, duplicates, bad records), the stages it went
  through, why it failed or was rejected, retries in progress, the bad-transactions file to download, and Cancel.

How it fits together:

```
browser ──▶ gateway :8000 ──▶ worker  /api/v1/files/**          (checks the user's token again)
               │   └────────▶ API     /api/v1/transactions/**
               └─ sign-in ──▶ keycloak :8180 (realm transaction-aggregation)
```

- The **gateway** is the only way in. It signs users in with Keycloak (OpenID Connect, authorization code) and keeps
  their tokens on the server; the browser only gets an HttpOnly session cookie (sessions are in Postgres, schema
  `gateway`, so instances share them). Unauthenticated API calls get 401, pages redirect to the login. It proxies
  `/api/v1/files/**` to the worker and `/api/v1/transactions/**` to the API, with the user's access token and without
  their cookies. Changes need the CSRF token (the UI sends the `XSRF-TOKEN` cookie back as `X-XSRF-TOKEN`). Signing
  out ends the Keycloak session too.
- **Keycloak** imports the realm from `keycloak/realm-transaction-aggregation.json` on first start: the `gateway`
  client, the roles `user` and `admin`, and the demo users. The `${...}` values in it come from the secrets.
  Admin console: http://localhost:8180/admin (`admin`, `secrets/keycloak_admin_password`). The realm is only imported
  into an empty Keycloak; to re-import after editing the file, `docker compose rm -sf keycloak` and remove its
  `keycloak-data` volume.
- The **worker's file API** checks the token itself (its signature, against Keycloak's keys, and its issuer) and
  records who uploaded each file (the token's subject). Users see only their own files; `admin` sees all. Someone
  else's file answers 404.

| Method | Path (through the gateway) | |
|---|---|---|
| `POST` | `/api/v1/files` | Upload (multipart: `file`, optional `sourceSystem`, `businessDate`, `expectedRecordCount`); 201 with the file |
| `GET` | `/api/v1/files?page=0&size=20` | The user's files, newest first |
| `GET` | `/api/v1/files/{fileId}` | One file: state, progress, counts, errors, retries |
| `GET` | `/api/v1/files/{fileId}/bad-records` | Its bad-transactions file |
| `POST` | `/api/v1/files/{fileId}/cancel` | Cancel (at once if queued, at the next checkpoint if processing) |
| `GET` | `/api/me` | The signed-in user and their roles (the gateway's own) |

To work on the UI alone: `cd transaction-aggregation-gateway/ui && npm install && npm run dev` serves it on
http://localhost:5173, proxying to the gateway on 8000 (sign in there first). `npm run check` type-checks and lints;
the gateway's Maven build runs both and builds the UI into its jar (`-Dui.skip` to leave it out).

**Secrets** (database, Grafana and Keycloak passwords, the gateway's client secret, the demo users' passwords, S3
credentials) are Docker Compose secrets: one file each in `secrets/`,
which is git-ignored (`secrets.example/` lists them). Each is mounted read-only under `/run/secrets` in only the
services that need it, never put in the environment, so `docker compose config` and `docker inspect` don't show them.
The API and worker read theirs as Spring configuration (`spring.config.import: configtree`), the file name being the
property name, e.g. `spring.datasource.password`; their configuration holds no default passwords. To run a service
outside Docker, set `DB_PASSWORD`, or point `SECRETS_DIR` at a folder of such files.

Postgres only applies `secrets/postgres_password` when it creates its database. With a `postgres-data` volume created
before secrets were introduced, put the old password (`transactions`) in that file, or change the password in
Postgres to the file's value (connecting with the old one):

```sh
docker compose exec -T -e PGPASSWORD=transactions postgres psql -U transactions -d transactions \
  -c "ALTER USER transactions PASSWORD '$(cat secrets/postgres_password)'"
```

**Postgres access**: every connection needs the password, including from inside the container
(`postgres/pg_hba.conf` replaces the image's default, which trusts local connections), and port 5432 is published on
this machine's loopback only, not the network. `scripts/psql.sh` opens `psql` with the password taken from the
container's secret file, e.g. `scripts/psql.sh -c "select count(*) from transactions"`.

Health checks: `http://localhost:8090/actuator/health` (API) and `http://localhost:8081/actuator/health` (worker).
Dashboards and alerts: see [Observability](#observability).

To run a service from the IDE instead, start only the infrastructure (`docker compose up -d postgres kafka`) and run
it with profile `local` (`SPRING_PROFILES_ACTIVE=local`): the defaults in its `application-local.yml` point at
`localhost`. Without a profile, a service has no database or URLs and doesn't start.

Tests use Testcontainers, so they need Docker. Without a local JDK 25 they can be run in a container:

```sh
cd transaction-aggregation-api
docker run --rm -v "$PWD":/workspace -w /workspace -v tas-m2:/root/.m2 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal -e TESTCONTAINERS_RYUK_DISABLED=true \
  eclipse-temurin:25-jdk ./mvnw -B test
```

## Deploying to AWS

A PoC deployment with Terraform (`infra/`), sized for a small budget and the AWS free plan, which doesn't offer MSK
or Amazon Managed Grafana: Kafka, Grafana and Keycloak are self-hosted. Always on, it costs roughly **$150-160 a
month**, so deploy it for demos and tests and tear it down afterwards.

| Concern | AWS |
|---|---|
| Gateway, API, worker, Keycloak | ECS Fargate (ARM64), 0.5 vCPU / 1 GB tasks |
| Service settings | The config server (one task, 0.25 vCPU / 0.5 GB, Fargate's smallest) serves `config-repo/` from `main`; see [Configuration](#configuration) |
| Gateway autoscaling | 1-3 tasks, on CPU (60%) and requests per task |
| API autoscaling | 1-4 tasks, on CPU (60%); reached only by the gateway and the worker |
| Worker autoscaling | 1-6 tasks, on its consumer lag on `transaction-events` (kafka-exporter's, published to CloudWatch by the collector) |
| Ingress | Application Load Balancer to the gateway (the demo UI and the APIs), Keycloak (`/auth`) and Grafana (`/grafana`), from `allowed_cidrs` only (or through an SSM tunnel, `app_tunnel_command`). With a domain (`DOMAIN_NAME`): HTTPS with a free ACM certificate, HTTP redirected; without: plain HTTP on the load balancer's own name |
| Login | Keycloak (one task, data in RDS schema `keycloak`), the realm imported from `keycloak/` on first start; its secrets and the demo users' passwords generated into SSM (`keycloak_secret_parameters` output) |
| Kafka | One KRaft broker (the same `apache/kafka` image and settings as locally) on a `t4g.small` EC2 instance, topics on a separate EBS volume that survives instance replacement; inside the VPC only, plaintext; shell through SSM Session Manager |
| Postgres | RDS PostgreSQL 17, `db.t4g.micro`, single-AZ |
| Files | S3 bucket; the worker uses its task role (no access keys) |
| Database passwords | One per service user plus the master user's, generated by Terraform into SSM Parameter Store, never in the Terraform state; the `db-setup` task (run by the apply) sets them in the database. See [Secrets](#secrets) |
| Metrics, alerts | Amazon Managed Service for Prometheus with the same `alerts.yml`, alert emails via SNS |
| Dashboards | Grafana as an ECS task reading Managed Prometheus, with the same dashboard; no state of its own (provisioned from files on each start); admin password in SSM Parameter Store (`grafana_admin_password_parameter` output) |
| Logs | CloudWatch Logs, 7 days |
| Cost | AWS Budget emails at 50%, 80% and 100% of `monthly_budget_usd` |

Two GitHub Actions workflows do the work; you apply only the bootstrap, once, locally:

| | What | When |
|---|---|---|
| `infra/bootstrap/` | Image repositories (ECR), the Terraform state bucket, and the two roles GitHub Actions assumes (OIDC, no stored keys) | Once, locally; kept when the stack is torn down |
| `images` workflow | Builds images and creates a release tag for each set (below) | PRs to `main` and pushes to `main` touching a service's folder (or `config/`, which counts for both) |
| `deploy` workflow | Deploys a release by hand, and infrastructure changes by themselves (below) | By hand (a release, or `destroy`); pushes to `main` touching `infra/` or the deployed parts of `observability/` |

**Releases** tie what's in ECR to what's deployed: a release tag names one image of each service, and both carry
that tag in ECR.

| When | The images workflow |
|---|---|
| A PR to `main` is opened or updated | Tests the changed services, builds both images as `v<next>-pr.<number>` (e.g. `v0.1.4-pr.14`) and creates or updates a **draft release** of that name |
| The PR is closed or merged | Deletes its draft release (its images expire from ECR after 14 days) |
| A change is merged (pushed) to `main` | Builds the changed services as `v<next>`, gives the unchanged ones the same tag by re-tagging the previous release's image (no rebuild), and publishes **release** `v<next>` with the list of images and the changes |

Versions are SemVer, starting at `v0.1.0`: each merge bumps the patch number; label the PR `release:minor` or
`release:major` to bump more.

What the deploy workflow runs for each change merged to `main`:

| Changed | Runs |
|---|---|
| `infra/` (stack), `observability/prometheus/alerts.yml` (alert rules, deployed to Managed Prometheus), `observability/grafana/dashboards/` (Grafana's dashboards), `keycloak/` | Plan with the deployed release, your approval, apply that exact plan |
| A service (or `config/`), with or without the above | Waits for the images workflow's new release, plans with it, your approval, apply |
| `infra/bootstrap/`, the rest of `observability/` (local-only Prometheus, Alertmanager, blackbox config) | Nothing |

Once:
1. Install Terraform 1.11+ and the AWS CLI, and sign in (`aws configure` or `aws sso login`).
2. Check that your account and region offer Amazon Managed Service for Prometheus (the other services are core
   ones: ECS, EC2, RDS, S3, the load balancer, CloudWatch, SNS, SSM).
3. In `infra/bootstrap/terraform.tfvars` (git-ignored; see the `.example`), set `region` and
   `github_oidc_sub_prefix`: the repository's `sub_claim_prefix` from
   `curl -s https://api.github.com/repos/<owner>/<repo>/actions/oidc/customization/sub` (newer repositories use
   immutable subjects with owner and repository ids).
4. For HTTPS, also set `domain_name` there, e.g. `demo.example.com`, a subdomain of a domain you own (optional).
5. `terraform -chdir=infra/bootstrap init && terraform -chdir=infra/bootstrap apply`. With a domain, add the
   `certificate_validation_record` output's CNAME at your DNS provider; ACM issues the certificate a few minutes
   later (`terraform -chdir=infra/bootstrap apply` again shows `certificate_status: ISSUED`) and renews it by itself
   while the record stays. Deploy only after it's issued: the stack looks the certificate up.
6. In GitHub, Settings > Environments: create **`aws`**, add yourself as a required reviewer, and limit its
   deployment branches to `main`. The deploy workflow refuses to run while `aws` has no required reviewers, since
   applying would then not wait for approval. If you're the only reviewer, leave "Prevent self-review" off.
7. Settings > Secrets and variables > Actions. No AWS keys are stored anywhere: each run gets a short-lived
   OIDC token from GitHub naming this repository, and AWS exchanges it for temporary credentials of the bootstrap's
   roles, which trust only this repository. These settings say which roles, bucket and region, plus the stack's
   inputs (the bootstrap values come from `terraform -chdir=infra/bootstrap output`):

   | Kind | Name | Value | Used by |
   |---|---|---|---|
   | Variable | `AWS_REGION` | bootstrap output `AWS_REGION` | both |
   | Variable | `AWS_ROLE_ARN` | bootstrap output `AWS_ROLE_ARN` | images |
   | Variable | `AWS_TERRAFORM_ROLE_ARN` | bootstrap output `AWS_TERRAFORM_ROLE_ARN` | deploy |
   | Variable | `AWS_TERRAFORM_PLAN_ROLE_ARN` | bootstrap output `AWS_TERRAFORM_PLAN_ROLE_ARN` | deploy (pull request plans) |
   | Variable | `TF_STATE_BUCKET` | bootstrap output `TF_STATE_BUCKET` | deploy |
   | Secret | `ALLOWED_CIDRS` | JSON list of who may call the API, e.g. `["203.0.113.7/32"]` (your IP: `curl -s https://checkip.amazonaws.com`) | deploy |
   | Secret | `ALERT_EMAIL` | where alerts and budget warnings go | deploy |
   | Variable, optional | `DOMAIN_NAME` | the bootstrap's `domain_name`, for HTTPS | deploy |

   The two secrets are also sensitive in Terraform, so the public run logs and plans don't show them. Both
   workflows check these first and name anything missing.

If a workflow fails with "Not authorized to perform sts:AssumeRoleWithWebIdentity", the token's subject doesn't
match the role's trust: compare `github_oidc_sub_prefix` with the endpoint above. The images role accepts `main`
and pull requests; the terraform role `main` and the `aws` environment; the read-only plan role pull requests and
other branches.

Deploy a release: Actions > **deploy** > Run workflow (`apply`), with the release tag, e.g. `v0.1.3`, or a PR's draft,
e.g. `v0.1.4-pr.14`, to try a branch before merging (there's one environment, so it replaces what's deployed). Empty
keeps the deployed release, or on the first deploy takes the latest published one. A merge that changes a service
deploys its new release the same way, by itself up to the approval. The run summary shows the plan; approve the
**apply** job to apply it.

Pull requests that change the stack or a service run **deploy** up to the plan, with a read-only role and without the
state lock, and show it in the run summary. When the pull request also changes a service, the plan waits for the
images workflow and uses the pull request's own images (`v<next>-pr.<number>`); otherwise the deployed release. Only
main applies: a run from a pull request or another branch never has an apply job, and its role couldn't change
anything anyway. Pull requests from forks aren't planned (GitHub gives them no secrets).

Looking at the data: the database only accepts connections from inside the VPC. Install the Session Manager plugin
(`brew install --cask session-manager-plugin`), run the `db_tunnel_command` output (it forwards `localhost:15432` to
the database through the Kafka host, with no open ports) and connect to `localhost:15432`, database `transactions`,
SSL required: as the master user `transactions` (password: `db_password_parameter` output), or, to see only what a
service sees, as its user (`db_users` and `db_password_parameters` outputs).

Reaching the app when your IP isn't in `ALLOWED_CIDRS` (it changed, or you're elsewhere): the same kind of tunnel,
to the load balancer. Point the app's name at this machine and run the `app_tunnel_command` output from the
repository root (it forwards `localhost:443` to the load balancer's private address through the Kafka host):

```sh
sudo sh -c 'echo "127.0.0.1 demo.lebezee.com" >> /etc/hosts'   # your domain_name
$(terraform -chdir=infra output -raw app_tunnel_command)
```

Then open the `url` output as usual: the certificate, the Keycloak login and Grafana all work, since the browser
still uses the real name. It needs your AWS credentials (`ssm:StartSession`, `ec2:DescribeNetworkInterfaces`), not
an allowed IP, and opens nothing to the internet. The session ends with Ctrl-C or after SSM's idle timeout (20
minutes by default); run it again. Remove the `/etc/hosts` line afterwards, or the name only works while the tunnel
runs. `ALLOWED_CIDRS` can even be `[]`, leaving the tunnel as the only way in.

Tear down (the images and bootstrap stay): Actions > **deploy** > Run workflow with `destroy`, then approve.

State is in the bootstrap's S3 bucket, so local runs work too:
`terraform -chdir=infra init -backend-config=bucket=<TF_STATE_BUCKET> -backend-config=region=<region>`.

With a domain, after the first deploy add the `dns_record` output at your DNS provider (a CNAME from your domain to
the load balancer). Then confirm the SNS subscription email, open the demo at the `url` output and sign in as `demo`
(its password: `aws ssm get-parameter --with-decryption --name <keycloak_secret_parameters.demo-user-password>
--query Parameter.Value --output text`), and open Grafana at `grafana_url` (anyone allowed can view; sign in as
`admin` with the password from the `grafana_admin_password_parameter` output to change things). Input files go in the `files_bucket` output, announced by a file event with their `s3://` location.
Kafka is only reachable inside the VPC,
so the generator scripts can't publish events to it from your machine: run them from inside the VPC (for example as
a one-off ECS task), which this PoC doesn't automate yet. The cost trade-offs (public subnets instead of NAT, a single
Kafka broker, a single-AZ database, plain HTTP without a domain) are listed in `The Journey/MVP Assumptions.md`.

## Configuration

Every setting a service uses is in one of three places:

| Where | What |
|---|---|
| `<service>/src/main/resources/application.yml` | Baked into the image: what's the same everywhere (schemas, health checks, metrics, routes, the management port) |
| `<service>/src/main/resources/application-local.yml` | Baked into the image, profile `local`: what differs per environment (ports, the database, URLs, buckets, topics, tunables), with defaults for `localhost` and environment variables Docker Compose sets. Used locally and by the tests |
| `config-repo/` | Profile `aws`: the same properties as `application-local.yml`, with the deployment's values. `application-aws.yml` for all services (the database), `<service>-aws.yml` for one. Served by the config server from `main`, applied over `application.yml` |

A new environment-specific setting goes in both `application-local.yml` and the service's `config-repo/` file;
`application.yml` has no environment variables (`${...}`) other than the config server's switches.

Secrets aren't in any of them: locally they're Docker Compose secrets (`secrets/`), on AWS SSM parameters that ECS
passes to the tasks as environment variables, which `config-repo/` names explicitly (e.g. `spring.datasource.password:
${DB_PASSWORD}`; the config server serves the placeholder, the service fills it in).

On AWS the task definitions set only `SPRING_PROFILES_ACTIVE=aws`, `CONFIG_SERVER_ENABLED=true` and
`CONFIG_SERVER_URL`, plus the secrets (`config_client_environment` in `infra/ecs.tf`). Environment variables override
`config-repo/`, so the task definitions set nothing else. Keycloak, Grafana, the collector and Kafka aren't Spring
services; their settings stay in Terraform.

- **Read at startup only.** Change a file in `config-repo/`, merge it, then restart the service:
  `aws ecs update-service --cluster transaction-aggregation --service <name> --force-new-deployment` (or "Update
  service > Force new deployment" in the console). A deploy of the same release doesn't restart anything.
- **No start without it.** On AWS a service waits up to about 2 minutes for the config server, then fails to start
  rather than run without its settings.
- **Values from the stack** (the database host, the bucket, the Keycloak URLs) are written into `config-repo/` as they
  are. After each apply, the deploy workflow compares them with the stack (`config_repo_values` output) and warns
  where they differ, e.g. after a rebuild; update `config-repo/` and restart the services.
- Locally, `config-server` (Docker Compose) serves the working copy's `config-repo/`, uncommitted changes included:
  `curl localhost:8888/transaction-aggregator-ingestion-worker/aws` shows exactly what an AWS worker gets.

## Secrets

Secrets are generated, never written by hand or committed: locally `scripts/init-secrets.sh` writes random values to
the git-ignored `secrets/` (Docker Compose secrets, mounted as files); on AWS Terraform generates them into SSM
Parameter Store (SecureString) with write-only arguments, so they're never in the Terraform state, and ECS passes
each task only its own. Configuration names them with a placeholder (`password: ${DB_PASSWORD}`), never the value.

### Database users

Each service has its own database user, named like the schema it owns, and no access to the others' schemas:

| User = schema | Service |
|---|---|
| `aggregation` | The aggregation API (its `transactions` table) |
| `file_ingestion` | The ingestion worker |
| `gateway` | The gateway (sessions) |
| `keycloak` | Keycloak (AWS only; locally it keeps its own dev store) |

The master user (`transactions`) is for administration only: `db-setup` and looking at the data. `postgres/setup/`
creates the users and schemas, hands existing tables to their owners (and moved the API's table from `public`), and
sets every user's password. It changes only what differs, so it runs every time: locally the `db-setup` service
before the services start, on AWS the `db-setup` ECS task, which the apply runs (`infra/db-setup.tf`) before deploying
the services whenever the script, a password or the database changes. On AWS that uses the AWS CLI where Terraform
runs (GitHub's runners have it).

### Leak guard

The **secrets** workflow runs on every pull request and push to main, and fails when:

- a secret property (a password, secret, key, token or credentials) in `config-repo/` or a service's
  `application*.yml` has a value instead of a placeholder (`.github/scripts/check-secret-properties.sh`, which runs
  locally too, with yq and jq);
- gitleaks finds a secret-looking string in the commits (`.gitleaks.toml` lists the allowed false positives).

Turn on GitHub's secret scanning and push protection as well (Settings > Code security), which block known token
formats before they're pushed.

### Rotating secrets

On AWS each generated secret has a version in the `secret_versions` variable (`infra/variables.tf`). To rotate one,
set its version one higher (in `terraform.tfvars`, listing the whole map, or in the default) and apply; Terraform
generates a new value into SSM. What else it needs:

| Secret | After the apply |
|---|---|
| `db-aggregation-password`, `db-file-ingestion-password`, `db-gateway-password`, `db-keycloak-password` | The apply's `db-setup` sets the new password in the database. Restart that service straight away (`aws ecs update-service --cluster transaction-aggregation --service <name> --force-new-deployment`): open connections keep working, new ones fail until the tasks restart with the new value |
| `db-password` (master) | Nothing: RDS takes it during the apply, and only `db-setup` uses it |
| `gateway-client-secret` | Keycloak imports the realm only on its first start, so copy the new value from SSM into Keycloak (admin console > realm `transaction-aggregation` > Clients > `gateway` > Credentials), then restart the gateway. Sign-in fails until both have it |
| `keycloak-admin-password`, `demo-user-password`, `demo-admin-password` | Keycloak uses them only on its first start: after the apply, set the new value (from SSM) in the admin console |
| `grafana-admin-password` | Restart Grafana: it keeps no state on AWS, so it sets the admin password on every start |

Locally: change the file in `secrets/` and run `docker compose up -d`. `db-setup` sets the database users' new
passwords on every run; for the master password (`postgres_password`), change it in Postgres too (see
[Running](#running)); Keycloak's and Grafana's apply only to a new volume, or change them in the app.

## Code style

Style is checked on every build: `./mvnw verify` (or `test`, `package`) fails on a violation.

- **Java**: [Spring Java Format](https://github.com/spring-io/spring-javaformat) for formatting, and Spring's
  Checkstyle rules (`config/checkstyle`, shared by the services), minus licence headers, `@author` tags,
  `package-info.java` files and boilerplate Javadoc tags, plus one addition: method and constructor parameters must
  be `final`. To fix formatting, run `./mvnw spring-javaformat:apply` in
  the service's folder; IDE plugins for IntelliJ and Eclipse apply the same formatting on save.
- **Python** (`transaction-generator/`): [Ruff](https://docs.astral.sh/ruff/) for linting and formatting
  (`ruff.toml`). From the repository root:

  ```sh
  ruff check . && ruff format --check .     # check
  ruff check --fix . && ruff format .       # fix what can be fixed automatically
  ```

  Ruff isn't needed to run the scripts (standard library only); install it with `pipx install ruff` or run it with
  `uvx ruff`.
- **Everything else**: `.editorconfig` sets indentation, line endings and final newlines for editors.

Docker image builds skip the checks (the shared config isn't in their build context); they belong in development
and CI.

## Observability

| | URL | |
|---|---|---|
| Grafana | http://localhost:3000 | "Transaction Aggregation" dashboard (anonymous view; sign in as `admin` with `secrets/grafana_admin_password` to edit) |
| Prometheus | http://localhost:9090 | Metrics, alert rules and their state (`/alerts`) |
| Alertmanager | http://localhost:9093 | Firing alerts; no notification receiver configured locally |

Config is in `observability/`. Each service exposes `/actuator/prometheus` and `/actuator/health` on its management
port (API 8090, worker 8081), never on the public API port.

**Health.** `/actuator/health` lists its components: the API needs its database (`db`), the worker needs Kafka
reachable with its listener running (`kafka`). These are in the readiness group only, so a lost dependency takes an
instance out of traffic without restarting it. blackbox-exporter probes both endpoints, so Prometheus sees a service
that is running but unhealthy, not just one that is down.

**Logs.** The API, worker and gateway log every request on entry (method, path and query, caller, size) and on
exit (status, time taken, user), except actuator requests and the UI's static assets. Every line written while
handling a request carries its id and, once signed in, the user (MDC, `logging.pattern.correlation`):

```
... [nio-8000-exec-1] [6858b368-2a5c-4a6c-87d8-948900887dbf,demo-user] c.t.gateway.web.RequestLoggingFilter : Response 200 to GET /api/v1/files in 42 ms
```

The gateway gives each request its id (a caller's own `X-Request-Id` is kept if it is a plain token of up to 64
characters), returns it in the response's `X-Request-Id` and forwards it to the worker or API, which log the same id.
To follow a request, search the services' logs for its id (CloudWatch Logs on AWS). The user is the Keycloak username
at the gateway and the token's subject (`sub`) at the worker; the API has no users.

**Metrics** (beyond JVM, HTTP, database pool and Kafka client metrics):

| Metric | From | Meaning |
|---|---|---|
| `kafka_consumergroup_lag` | kafka-exporter | Events waiting per partition, as the broker sees it (still reported when the worker is down) |
| `ingestion_events_total{outcome}` | worker | Events by outcome: `created`, `duplicate`, `unreadable`, `invalid`, `conflict`, `rejected` |
| `ingestion_retries_total` | worker | Failed attempts at a poll that will be retried (API or Kafka unavailable) |
| `ingestion_last_success_seconds` | worker | When a poll last completed (Unix time) |
| `ingestion_transactions_total{outcome}` | API | Transactions by outcome, counted after commit |
| `ingestion_batch_size` | API | Transactions per ingestion request |

**Alerts** (`observability/prometheus/alerts.yml`; `critical` pages, `warning` waits for working hours):

| Alert | Severity | Fires when |
|---|---|---|
| `ServiceDown` | critical | A service doesn't answer scrapes for 1 minute |
| `ServiceUnhealthy` | critical | A health endpoint isn't 200 for 2 minutes |
| `ConsumerLagBehind` | warning | Clearing the backlog at the current pace would take over 1 minute, for 5 minutes |
| `ConsumerLagCritical` | critical | ... over 15 minutes, for 10 minutes |
| `IngestionStalled` | critical | Events are waiting but no poll has completed for 5 minutes |
| `IngestionRetrying` | warning | The worker has been retrying for about 5 minutes |
| `BatchRejected` | critical | The API rejected whole batches (worker/API contract mismatch) |
| `BadTransactionRateHigh` | warning | Over 2% of events can't be stored, for 15 minutes (usual: ~0.5%) |
| `TransactionConflicts` | warning | Any transaction conflicts with a stored one (needs reconciliation) |
| `ApiErrorRateHigh` | critical | Over 1% of API requests fail with a 5xx, for 5 minutes |
| `ApiLatencyHigh` | warning | An endpoint's p95 is over 500 ms, for 10 minutes |
| `DatabasePoolSaturated` | warning | Requests wait for a database connection, for 5 minutes |
| `JvmMemoryPressure` | warning | Over 90% of the heap stays in use after GC, for 10 minutes |

Lag is alerted on as time ("how long to catch up at the current pace"), not as a count of events, so the
thresholds hold at both quiet and payday volumes. The rules have unit tests:

```sh
docker run --rm --entrypoint promtool -v "$PWD/observability/prometheus:/etc/prometheus:ro" \
  prom/prometheus:v3.1.0 test rules /etc/prometheus/alerts.test.yml
```

To get notified, add a receiver (Slack, PagerDuty, ...) in `observability/alertmanager/alertmanager.yml`; the file
shows how.

## Ingestion worker

The worker transforms source transactions to the canonical format and sends them to
`POST /api/v1/transactions/batch`, from two sources with their own contracts:

| | Transaction events | Files |
|---|---|---|
| Input | One event per transaction on `transaction-events` | A file event on `transaction-files` pointing at a file in S3 |
| What can't be stored | An event on `bad-transactions` | A row in the file's **bad-transactions file**, written to S3 |
| Feedback | None; the sender assumes success | A **file outcome event** on `transaction-file-outcomes` |

Both use the same transform; the API is the single judge of a valid transaction.

### Transaction events

The worker consumes `transaction-events` one Kafka poll at a time (up to 500 events, `KAFKA_MAX_POLL_RECORDS`; split
into API batches of `AGGREGATION_API_BATCH_SIZE`).

- **Events** are JSON objects with the source's snake_case fields (`transaction_id`, `amount`, ...), keyed by
  `customer_id`. The transform renames fields, trims text and treats blank as missing. It doesn't validate: the API
  is the single judge of a valid transaction.
- **Every event is either stored or put on `bad-transactions`** before its offset is committed. A bad transaction
  carries the `reason` (`UNREADABLE`, `INVALID`, `CONFLICT`, `REJECTED`), the `errors`, the source
  topic/partition/offset and the original event unchanged, so it can be fixed and replayed.
- **When the API or Kafka is unavailable** (connection failure, 5xx), the poll is retried with backoff (1s doubling to
  30s) until it succeeds; nothing is skipped. This is safe because the API stores idempotently. Delivery is at least
  once, so after a retry a bad transaction can appear twice; the source offset identifies repeats.
- Logs carry counts and Kafka coordinates only, never transaction content.

### Files

A file event on `transaction-files`, keyed by file id, announces a file to ingest:

```json
{
  "fileId": "8f0c3a8e-6c41-4c55-9d1b-2f4f5f7f1c10",
  "location": "s3://transaction-files/incoming/2026-10-01/transactions.csv",
  "fileName": "transactions.csv",
  "sourceSystem": "CORE_BANKING",
  "businessDate": "2026-10-01",
  "format": "CSV",
  "expectedRecordCount": 33119,
  "sizeBytes": 2684160
}
```

Only `fileId` and `location` are required; `format` (`CSV` with a header row, or `JSONL`) defaults from the file name.
`sizeBytes` is only shown in the UI (uploads through the UI record it themselves).
Records have the same snake_case fields as transaction events. The file id follows the file everywhere.

The worker records the event in its database (schema `file_ingestion`, through JPA) and acknowledges it straight
away. Files are
then processed **one at a time, oldest first**: the file is streamed from S3 (constant memory, any size), each record
transformed and sent to the API in batches of `AGGREGATION_API_BATCH_SIZE`. Records the API doesn't store, or that
can't be read at all, are saved with the batch. When the whole file is done, they're written to its
**bad-transactions file** next to the input: `s3://<bucket>/bad-transactions/<file id>/<name>.bad.<csv|jsonl>`
(`BAD_FILES_BUCKET`, `BAD_FILES_PREFIX`). It's in the input's format and column order so it can be fixed and
resubmitted: CSV gains `bad_record_number`, `bad_reason` and `bad_errors`; JSON Lines lines are
`{"record_number": 3, "reason": "INVALID", "errors": [...], "record": {...}}`. No file is written when nothing failed.

| State | Meaning |
|---|---|
| `QUEUED` | Waiting for the file before it to finish |
| `PROCESSING` | Being read and sent to the API |
| `COMPLETED` | Every record sent; `bad_records` and `bad_file` say what couldn't be stored and where it is |
| `REJECTED` | The file event was invalid (`errors` says why); the file wasn't read |
| `FAILED` | The file is missing, forbidden or unreadable, or processing kept failing |
| `CANCELLED` | Cancelled on request |

- **Progress and recovery.** Each batch's outcome (its failed records and the checkpoint after it) is saved in one
  transaction. After a crash or restart the file in progress resumes after its last checkpoint; a batch sent again is
  harmless, since the API stores idempotently and a record's first failure is kept. On a clean shutdown processing
  stops before the next record. The database knows nothing about Kafka; where a file event sat is only logged.
- **Failed records** are staged in the database (`file_ingestion.file_bad_records`) with each checkpoint, since S3
  can't append and they must survive a restart; the bad-transactions file is written from them once the file is read.
  They stay queryable for 30 days after the file finishes (`FILES_BAD_RECORD_RETENTION`), then a job deletes them; the
  bad-transactions file keeps them for good.
- **Retries.** If S3 or the API is unavailable the file is tried again from its checkpoint, 5 s doubling to 5 minutes;
  after 10 attempts without progress (`FILES_MAX_ATTEMPTS`) it's `FAILED`. The row shows `attempts`, `last_error` and
  `next_attempt_at` meanwhile.
- **Resubmitting.** A file event for a known file id is ignored, unless that file ended `REJECTED`, `FAILED` or
  `CANCELLED`: then it's queued again.
- **Cancelling.** `{"fileId": "...", "action": "CANCEL"}` on `transaction-files` cancels a queued file at once, and
  stops a file being processed at its next checkpoint. Records already sent stay stored; no bad-transactions file is
  written.
- **Outcome events.** When a file reaches a final state, an event with its outcome and counts (`recordsRead`,
  `recordsCreated`, `recordsDuplicate`, `badRecords`, `badFile`, `errors`) goes to `transaction-file-outcomes`, keyed
  by file id. It's written in the same database transaction as the final state (an outbox) and relayed to Kafka
  afterwards, so it's never lost or sent for a change that didn't happen.

```sh
scripts/psql.sh -c \
  "select file_id, state, checkpoint_record, records_read, bad_records, bad_file from file_ingestion.files order by received_at"
```

Several worker instances can run, but only one processes files: the **file processing leader**, elected through a
lease in `file_ingestion.file_processing_leader`. Every instance runs the same heartbeat
(`FILES_LEADER_RENEW_INTERVAL`, default 10 s): the leader renews its lease, the others take it over once it has
expired, i.e. the leader hasn't renewed for `FILES_LEADER_LEASE_DURATION` (default 30 s) because it crashed, stalled
or lost the database. Expiry uses the database's clock. Any instance records file events; which one consumes them is
unrelated to leadership. Starting a file, every checkpoint and every final state reached by processing are written
only while the writer's lease is current, so an instance that lost leadership without noticing has its writes
refused and stops; the new leader resumes the file from its last checkpoint. A leader shutting down releases its
lease, so another takes over at once. `FILES_INSTANCE_ID` names an instance (default: host name plus a random suffix).

`transaction-files` has exactly one partition, so one instance consumes file events, in order, and the worker
refuses to start if it has more. Kafka can't remove partitions, so a topic created earlier with more must be deleted
(once no file event is waiting on it) for the worker to recreate it:

```sh
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --delete --topic transaction-files
```

To submit a generated file locally (uploads to the S3 emulator, sends the file event, follows its progress in the
database and downloads the bad-transactions file next to the input):

```sh
python3 transaction-generator/submit_file.py transaction-generator/output/transactions_2026-10-01_2026-10-31.csv --wait
```

### Topics

This system owns its topics, and the worker defines them (`TopicConfiguration`, settings under
`transaction-aggregator.topics` in its `application.yml`). On startup, before consuming, it creates a missing topic,
adds partitions when the definition has more, and updates changed settings such as retention. It refuses to start if
it can't. The broker's auto-creation is off, so no other client can create a topic by accident.

| Topic | Partitions | Retention | Env prefix |
|---|---|---|---|
| `transaction-events` | 6 | 7 days (replay window) | `TOPIC_TRANSACTION_EVENTS_` |
| `bad-transactions` | 3 | 30 days (investigate and replay) | `TOPIC_BAD_TRANSACTIONS_` |
| `transaction-files` | 1, always (checked on startup; see below) | 30 days | `TOPIC_FILE_EVENTS_` |
| `transaction-file-outcomes` | 3 | Compacted: the latest outcome of every file | `TOPIC_FILE_OUTCOMES_` |

Each topic takes `_PARTITIONS`, `_REPLICAS`, `_MIN_ISR` and `_RETENTION` (e.g. `TOPIC_BAD_TRANSACTIONS_RETENTION=90d`).
Replicas and min in-sync replicas default to 1 for the single local broker; production needs at least 3 and 2.
Partitions can only grow: a topic with more partitions than its definition is left as it is (and logged). Adding
partitions moves keys to other partitions, so a customer's in-flight events may briefly be consumed out of order.
The replication factor of an existing topic is never changed.

Publishing a generated file's records as transaction events (temporary stand-in for the source systems; standard
library only, it pipes into the Kafka container's console producer):

```sh
docker compose up -d --build
python3 transaction-generator/publish_to_kafka.py transaction-generator/output/transactions_2026-10-01_2026-10-31.csv
python3 transaction-generator/publish_to_kafka.py <file> --limit 100      # first 100 records only
python3 transaction-generator/publish_to_kafka.py <file> --dry-run | head # print instead of publishing
```

Reconciling a run against the generator's `.summary.json`:

```sh
scripts/psql.sh -c "select currency, direction, count(*), sum(amount) from transactions group by 1, 2 order by 1, 2"
docker compose exec kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server localhost:9092 --topic bad-transactions
```

With the default generator output, the stored rows match `clean_unique_records` and the per-currency totals, and
`bad-transactions` holds one event per malformed record.

## Transaction ingestion

`POST /api/v1/transactions/batch` stores a batch of transactions (at most 1000, `INGESTION_MAX_BATCH_SIZE`) in
the canonical format and returns an outcome per transaction, in request order.

```json
{
  "transactions": [
    {
      "transactionId": "e0bd202c-54e1-4f3a-bba4-1ae0adf8f767",
      "sourceSystem": "CARD_SWITCH",
      "sourceReference": "CS000000000078",
      "customerId": "CUST00000231",
      "accountNumber": "1000002300",
      "accountType": "CHEQUE",
      "transactionType": "CARD_PURCHASE",
      "direction": "DEBIT",
      "amount": "622.45",
      "currency": "ZAR",
      "transactionTimestamp": "2026-10-01T00:15:50.226+02:00",
      "channel": "POS",
      "merchantName": "Kwela Supermarket",
      "merchantCategoryCode": "5411",
      "merchantCity": "Durban",
      "description": "KWELA SUPERMARKET DURBAN",
      "relatedTransactionId": null
    }
  ]
}
```

```json
{
  "total": 3, "succeeded": 2, "failed": 1,
  "results": [
    { "index": 0, "transactionId": "e0bd202c-…", "status": "SUCCESS", "outcome": "CREATED" },
    { "index": 1, "transactionId": "23f47a55-…", "status": "SUCCESS", "outcome": "DUPLICATE" },
    { "index": 2, "transactionId": "08f61b3f-…", "status": "FAILURE", "outcome": "INVALID",
      "errors": ["currency: must be an ISO 4217 currency code"] }
  ]
}
```

| Outcome | Status | Meaning |
|---|---|---|
| `CREATED` | SUCCESS | Stored for the first time |
| `DUPLICATE` | SUCCESS | Already stored with identical content; resending is safe |
| `INVALID` | FAILURE | Failed validation (see `errors`); resending it unchanged fails again |
| `CONFLICT` | FAILURE | The `transactionId`, or the `sourceSystem` + `sourceReference`, is already stored with different content |

HTTP status:
- **200** whenever the batch itself is acceptable, even if some or all transactions failed.
- **400** when the batch is empty or too large, or the body is not valid JSON. Nothing is stored.
- **5xx** on a server or database error. Nothing is stored (one database transaction per batch), and because
  ingestion is idempotent the whole batch can be retried.

Errors for the whole request use RFC 9457 problem details (`application/problem+json`).

## Transaction aggregation

`POST /api/v1/transactions/aggregates/query` returns one customer's aggregates over the half-open range
`[from, to)`, computed from the stored transactions on every request. It's a read, but it's a POST so that
identifiers such as the customer id and account numbers travel in the body. URLs end up in access logs, traces and
browser history; bodies don't. Responses carry `Cache-Control: no-store`.

```json
{
  "customerId": "CUST00000231",
  "from": "2026-10-01T00:00:00+02:00",
  "to": "2026-11-01T00:00:00+02:00",
  "groupBy": ["TRANSACTION_TYPE", "MONTH"],
  "filters": { "accountNumbers": ["1000002300"], "directions": ["DEBIT"], "channels": ["POS", "ONLINE"] },
  "timeZone": "Africa/Johannesburg",
  "page": 0,
  "size": 100
}
```

| Field | Required | Meaning |
|---|---|---|
| `customerId` | yes | The customer whose transactions are aggregated |
| `from`, `to` | yes | ISO-8601 date-times with offset; at most 366 days apart (`AGGREGATION_MAX_RANGE_DAYS`) |
| `groupBy` | no | Up to 3 of `ACCOUNT_NUMBER`, `ACCOUNT_TYPE`, `TRANSACTION_TYPE`, `DIRECTION`, `CHANNEL`, `MERCHANT_NAME`, `MERCHANT_CATEGORY_CODE`, `DAY`, `MONTH`, `YEAR` |
| `filters` | no | Any of `accountNumbers`, `accountTypes`, `transactionTypes`, `directions`, `channels`, `currencies`; each a list of accepted values |
| `timeZone` | no | IANA zone for `DAY`/`MONTH`/`YEAR` buckets, default `Africa/Johannesburg` |
| `page`, `size` | no | Paging over groups; `size` defaults to 100, max 1000 |

`CURRENCY` is always grouped, so amounts in different currencies are never added together.

```json
{
  "customerId": "CUST00000231", "from": "2026-09-30T22:00:00Z", "to": "2026-10-31T22:00:00Z",
  "groupBy": ["TRANSACTION_TYPE", "MONTH", "CURRENCY"], "timeZone": "Africa/Johannesburg",
  "page": 0, "size": 100, "totalGroups": 2,
  "groups": [
    {
      "dimensions": { "transactionType": "CARD_PURCHASE", "month": "2026-10-01", "currency": "ZAR" },
      "count": 42, "debitCount": 42, "creditCount": 0,
      "debitTotal": "8123.4500", "creditTotal": "0.0000", "netAmount": "-8123.4500",
      "minAmount": "12.0000", "maxAmount": "950.0000", "averageAmount": "193.4155"
    }
  ]
}
```

- Amounts are decimal strings with 4 decimal places. `netAmount` is `creditTotal - debitTotal`. `averageAmount` is
  rounded half-even.
- Time buckets are the first day of the bucket, in `timeZone`. A dimension with no value, e.g. a transaction with no
  merchant, is `null`; those groups sort last.
- A `REVERSAL` counts under its own direction; it isn't netted against the transaction it reverses.
- `from` and `to` are echoed in UTC (same instant as sent).
- An invalid request gives **400** with a problem detail whose `errors` lists every problem, e.g.
  `["customerId: must not be blank", "to: must be after from"]`. Errors name fields but never repeat the values sent,
  so customer ids and account numbers don't leak into error logs.
- `size` must be between 10 and `AGGREGATION_MAX_PAGE_SIZE`. The app refuses to start if the configured default or
  maximum page size is below 10.
