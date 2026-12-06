#!/bin/sh
# Removes everything scripts/aws-deploy.sh created, so it stops costing money. The database is deleted without a
# snapshot. The files bucket is only deleted when empty, unless force_destroy_bucket = true in terraform.tfvars.
set -eu
cd "$(dirname "$0")/.."
terraform -chdir=infra destroy
