# config-repo

The services' deployment settings, served by the config server (`transaction-aggregation-config-server`) from this
folder on `main`. Each service reads them once, at startup, over its baked-in `application.yml`.

| File | Applies to |
|---|---|
| `application-aws.yml` | Every service on AWS (profile `aws`) |
| `<service>-aws.yml` | That service on AWS, over `application-aws.yml` (e.g. `transaction-aggregation-gateway-aws.yml`) |

- **What goes here:** every non-secret setting a deployment changes from the defaults, under the property's real name
  (e.g. `spring.datasource.url`, not `DB_URL`).
- **What doesn't:** secrets (SSM on AWS), and settings for Keycloak, Grafana, the collector and Kafka (not Spring
  services; in Terraform).
- **Applying a change:** merge it, then restart the service: `aws ecs update-service --cluster transaction-aggregation
  --service <name> --force-new-deployment`.
- **Values from the Terraform stack** (database host, bucket, URLs) carry a comment naming their output; the deploy
  workflow warns when they no longer match the stack.
- **Check before merging:** `docker compose up -d config-server`, then
  `curl localhost:8888/<service>/aws` shows what that service will get.
