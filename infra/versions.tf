terraform {
  # 1.11+: write-only arguments, which keep the database password out of the state.
  required_version = ">= 1.11"

  # The bucket and region are given at init, e.g.
  #   terraform init -backend-config=bucket=<TF_STATE_BUCKET> -backend-config=region=<region>
  # (the bootstrap outputs). The deploy workflow does this; so can a local run.
  backend "s3" {
    key          = "stack/terraform.tfstate"
    encrypt      = true
    use_lockfile = true
  }

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.7"
    }
  }
}

provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Project   = var.name
      ManagedBy = "terraform"
    }
  }
}

data "aws_caller_identity" "current" {}

data "aws_availability_zones" "available" {
  state = "available"
  # Exclude Local Zones and Wavelength Zones.
  filter {
    name   = "opt-in-status"
    values = ["opt-in-not-required"]
  }
}

locals {
  name       = var.name
  account_id = data.aws_caller_identity.current.account_id
  # Two AZs: the minimum for the load balancer and RDS's subnet group.
  azs = slice(sort(data.aws_availability_zones.available.names), 0, 2)

  # Service discovery (Cloud Map): the worker calls the API, and the collector scrapes both, by these names.
  namespace         = "${var.name}.local"
  api_dns           = "transaction-aggregation-api.${local.namespace}"
  worker_dns        = "transaction-aggregator-ingestion-worker.${local.namespace}"
  config_server_dns = "config-server.${local.namespace}"
  db_name           = "transactions"
  # The master user: administration and db-setup only.
  db_username = "transactions"
  # Each service's own user, named like the schema it owns (postgres/setup/).
  db_users = {
    aggregation    = "transaction-aggregation-api"
    file_ingestion = "transaction-aggregator-ingestion-worker"
    gateway        = "transaction-aggregation-gateway"
    keycloak       = "keycloak"
  }
  worker_group = "transaction-aggregator-ingestion-worker"

  https = var.domain_name != ""
  # How people reach the demo.
  public_url = local.https ? "https://${var.domain_name}" : "http://${aws_lb.api.dns_name}"
  # The name the browser uses for it.
  app_host = local.https ? var.domain_name : aws_lb.api.dns_name
  # CloudWatch namespace for the metrics the collector publishes (the worker's consumer lag, for autoscaling).
  metrics_namespace = "TransactionAggregation"
}
