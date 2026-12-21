# Secrets

Docker Compose reads secrets from `secrets/` at the repository root, one file per secret holding just the value.
That folder is git-ignored; this one shows what it needs. Create it with random values:

```sh
scripts/init-secrets.sh
```

| File | Used by | What |
|---|---|---|
| `postgres_password` | postgres, API, worker | Password of the `transactions` database user |
| `s3_access_key_id`, `s3_secret_access_key` | worker | S3 credentials (the local emulator accepts any) |
| `grafana_admin_password` | grafana | Password of Grafana's `admin` user |
| `keycloak_admin_password` | keycloak | Password of Keycloak's `admin` user (admin console, master realm) |
| `gateway_client_secret` | keycloak, gateway | The gateway's OIDC client secret in the `transaction-aggregation` realm |
| `demo_user_password`, `demo_admin_password` | keycloak | Passwords of the demo users `demo` and `admin` (realm `transaction-aggregation`), set when the realm is first imported |

`postgres_password` only takes effect when Postgres creates its database, i.e. on an empty `postgres-data` volume.
For an existing volume, either put the password it was created with in the file, or change it in Postgres, connecting
with the old one:
`docker compose exec -T -e PGPASSWORD=<old> postgres psql -U transactions -d transactions -c "ALTER USER transactions PASSWORD '<new>'"`.
