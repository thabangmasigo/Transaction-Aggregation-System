# config-repo

The services' deployment settings, served by the config server (`transaction-aggregation-config-server`) from this
folder on `main`. Each service reads them once, at startup, over its baked-in `application.yml`. They set the same
properties as the service's `application-local.yml` (profile `local`, for local runs and tests), with AWS values.

| File | Applies to |
|---|---|
| `application-aws.yml` | Every service on AWS (profile `aws`) |
| `<service>-aws.yml` | That service on AWS, over `application-aws.yml` (e.g. `transaction-aggregation-gateway-aws.yml`) |

- **What goes here:** every property in the service's `application-local.yml`, under its real name (e.g.
  `spring.datasource.url`, not `DB_URL`), as a plain value. A new one goes in both files.
- **What doesn't:** secret values (SSM on AWS). A secret property names the environment variable ECS sets from SSM
  instead (e.g. `spring.datasource.password: ${DB_PASSWORD}`); the service fills it in at startup. Settings for
  Keycloak, Grafana, the collector and Kafka aren't here either (not Spring services; in Terraform).
- **Applying a change:** merge it, then restart the service: `aws ecs update-service --cluster transaction-aggregation
  --service <name> --force-new-deployment`.
- **Values from the Terraform stack** (database host, bucket, URLs) carry a comment naming their output; the deploy
  workflow warns when they no longer match the stack.
- **Check before merging:** `docker compose up -d config-server`, then
  `curl localhost:8888/<service>/aws` shows what that service will get.
