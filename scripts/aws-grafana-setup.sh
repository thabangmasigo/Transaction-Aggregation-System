#!/bin/sh
# Adds the data sources and the "Transaction Aggregation" dashboard to the Amazon Managed Grafana workspace, through
# its API with a service account token that expires after 10 minutes (never stored). Safe to run again: it updates
# what's already there. scripts/aws-deploy.sh runs it.
set -eu
cd "$(dirname "$0")/.."

tf() { terraform -chdir=infra "$@"; }

REGION=$(tf output -raw region)
WORKSPACE_ID=$(tf output -raw grafana_workspace_id)
ACCOUNT_ID=$(tf output -raw grafana_setup_service_account_id)
GRAFANA_URL=$(tf output -raw grafana_url)
PROMETHEUS_URL=$(tf output -raw prometheus_endpoint)

TOKEN=$(aws grafana create-workspace-service-account-token --region "$REGION" \
	--workspace-id "$WORKSPACE_ID" --service-account-id "$ACCOUNT_ID" \
	--name "setup-$(date +%s)" --seconds-to-live 600 \
	--query serviceAccountToken.key --output text)

# Creates, or updates when it exists, a resource; $1: collection path, $2: path of the existing one, $3: JSON body.
upsert() {
	status=$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $TOKEN" "$GRAFANA_URL$2")
	if [ "$status" = "200" ]; then method=PUT; path=$2; else method=POST; path=$1; fi
	curl -sf -X "$method" -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
		--data "$3" "$GRAFANA_URL$path" >/dev/null
	echo "$method $path"
}

# uid "prometheus": the dashboard refers to its data source by this uid, as locally.
upsert /api/datasources /api/datasources/uid/prometheus "$(python3 - "$PROMETHEUS_URL" "$REGION" <<'EOF'
import json, sys
print(json.dumps({
    "name": "Prometheus", "uid": "prometheus", "type": "prometheus", "access": "proxy",
    "url": sys.argv[1].rstrip("/"), "isDefault": True,
    "jsonData": {"httpMethod": "POST", "sigV4Auth": True, "sigV4AuthType": "ec2_iam_role", "sigV4Region": sys.argv[2]},
}))
EOF
)"

# CloudWatch: MSK (including consumer lag), load balancer, RDS and ECS metrics.
upsert /api/datasources /api/datasources/uid/cloudwatch "$(python3 - "$REGION" <<'EOF'
import json, sys
print(json.dumps({
    "name": "CloudWatch", "uid": "cloudwatch", "type": "cloudwatch", "access": "proxy",
    "jsonData": {"authType": "ec2_iam_role", "defaultRegion": sys.argv[1]},
}))
EOF
)"

for dashboard in observability/grafana/dashboards/*.json; do
	body=$(python3 - "$dashboard" <<'EOF'
import json, sys
dashboard = json.load(open(sys.argv[1]))
dashboard.pop("id", None)
print(json.dumps({"dashboard": dashboard, "overwrite": True}))
EOF
)
	curl -sf -X POST -H "Authorization: Bearer $TOKEN" -H 'Content-Type: application/json' \
		--data "$body" "$GRAFANA_URL/api/dashboards/db" >/dev/null
	echo "dashboard $dashboard"
done
