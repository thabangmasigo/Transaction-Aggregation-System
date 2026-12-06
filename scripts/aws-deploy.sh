#!/bin/sh
# Deploys the API and the ingestion worker to AWS (see infra/ and the README's "Deploying to AWS" section):
# creates the image repositories, builds and pushes ARM64 images, applies the rest of the infrastructure, then sets
# up Grafana. Needs terraform (1.11+), the AWS CLI with credentials, and Docker with buildx.
#
#   scripts/aws-deploy.sh [image-tag]     # default: the git commit, plus a timestamp if there are local changes
set -eu
cd "$(dirname "$0")/.."

TAG=${1:-$(git rev-parse --short HEAD)}
if [ -z "${1:-}" ] && ! git diff --quiet HEAD; then
	TAG="$TAG-$(date +%Y%m%d%H%M%S)"
fi

tf() { terraform -chdir=infra "$@"; }

[ -f infra/terraform.tfvars ] || { echo "Create infra/terraform.tfvars first (see infra/terraform.tfvars.example)" >&2; exit 1; }

tf init -input=false
# The repositories have to exist before images can be pushed to them.
tf apply -target=aws_ecr_repository.service

REGION=$(tf output -raw region)
API_REPO=$(tf output -json ecr_repositories | python3 -c 'import json,sys; print(json.load(sys.stdin)["transaction-aggregation-api"])')
WORKER_REPO=$(tf output -json ecr_repositories | python3 -c 'import json,sys; print(json.load(sys.stdin)["transaction-aggregator-ingestion-worker"])')

aws ecr get-login-password --region "$REGION" | docker login --username AWS --password-stdin "${API_REPO%%/*}"

# Fargate tasks run on Graviton (ARM64).
docker buildx build --platform linux/arm64 --push -t "$API_REPO:$TAG" transaction-aggregation-api
docker buildx build --platform linux/arm64 --push -t "$WORKER_REPO:$TAG" transaction-aggregator-ingestion-worker

tf apply -var "image_tag=$TAG"

if [ "$(tf output -raw grafana_workspace_id 2>/dev/null || true)" != "" ]; then
	scripts/aws-grafana-setup.sh
fi

echo
echo "API:     $(tf output -raw api_url)"
echo "Grafana: $(tf output -raw grafana_url 2>/dev/null || echo 'not enabled')"
