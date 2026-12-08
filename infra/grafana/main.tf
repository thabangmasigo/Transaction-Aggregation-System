# The Managed Grafana workspace's content: data sources and the dashboards in observability/grafana/dashboards.
# Its own root because the Grafana provider needs the workspace's URL and token before it can run, which a single
# apply that also creates the workspace can't give it. Apply after the stack (../), destroy before it.

terraform {
  required_version = ">= 1.11"

  required_providers {
    grafana = {
      source  = "grafana/grafana"
      version = "~> 4.57"
    }
  }
}

# The stack's outputs, from its local state.
data "terraform_remote_state" "stack" {
  backend = "local"
  config = {
    path = "${path.module}/../terraform.tfstate"
  }
}

locals {
  stack          = data.terraform_remote_state.stack.outputs
  dashboards_dir = "${path.module}/../../observability/grafana/dashboards"
}

provider "grafana" {
  url  = local.stack.grafana_url
  auth = local.stack.grafana_token
}

# uid "prometheus": the dashboard refers to its data source by this uid, as locally. Queries are signed with the
# workspace's IAM role.
resource "grafana_data_source" "prometheus" {
  type       = "prometheus"
  name       = "Prometheus"
  uid        = "prometheus"
  url        = trimsuffix(local.stack.prometheus_endpoint, "/")
  is_default = true

  json_data_encoded = jsonencode({
    httpMethod    = "POST"
    sigV4Auth     = true
    sigV4AuthType = "ec2_iam_role"
    sigV4Region   = local.stack.region
  })
}

# MSK (including consumer lag), load balancer, RDS and ECS metrics.
resource "grafana_data_source" "cloudwatch" {
  type = "cloudwatch"
  name = "CloudWatch"
  uid  = "cloudwatch"

  json_data_encoded = jsonencode({
    authType      = "ec2_iam_role"
    defaultRegion = local.stack.region
  })
}

resource "grafana_dashboard" "this" {
  for_each = fileset(local.dashboards_dir, "*.json")
  # Without the local id; Grafana assigns its own.
  config_json = jsonencode({
    for key, value in jsondecode(file("${local.dashboards_dir}/${each.value}")) : key => value if key != "id"
  })
  overwrite = true

  depends_on = [grafana_data_source.prometheus]
}

output "dashboards" {
  value = [for dashboard in grafana_dashboard.this : dashboard.url]
}
