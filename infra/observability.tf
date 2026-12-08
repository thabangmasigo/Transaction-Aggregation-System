# Managed observability: Amazon Managed Service for Prometheus (metrics, the existing alert rules), its alert
# manager to SNS email, Amazon Managed Grafana (the existing dashboard), CloudWatch Logs, and an AWS Budget.

resource "aws_prometheus_workspace" "this" {
  alias = local.name
}

# The same rules as locally (promtool-tested in observability/prometheus/alerts.test.yml).
resource "aws_prometheus_rule_group_namespace" "alerts" {
  name         = "transaction-aggregation"
  workspace_id = aws_prometheus_workspace.this.id
  data         = file("${path.module}/../observability/prometheus/alerts.yml")
}

resource "aws_sns_topic" "alerts" {
  name = "${local.name}-alerts"
}

resource "aws_sns_topic_subscription" "alerts_email" {
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = var.alert_email
}

resource "aws_sns_topic_policy" "alerts" {
  arn = aws_sns_topic.alerts.arn
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Sid       = "ManagedPrometheusAlerts"
      Effect    = "Allow"
      Principal = { Service = "aps.amazonaws.com" }
      Action    = ["sns:Publish", "sns:GetTopicAttributes"]
      Resource  = aws_sns_topic.alerts.arn
      Condition = {
        ArnEquals    = { "aws:SourceArn" = aws_prometheus_workspace.this.arn }
        StringEquals = { "aws:SourceAccount" = local.account_id }
      }
    }]
  })
}

# Routing and inhibition as in observability/alertmanager/alertmanager.yml, delivered by email through SNS.
resource "aws_prometheus_alert_manager_definition" "this" {
  workspace_id = aws_prometheus_workspace.this.id
  definition = yamlencode({
    alertmanager_config = yamlencode({
      route = {
        receiver        = "email"
        group_by        = ["alertname", "job"]
        group_wait      = "30s"
        group_interval  = "5m"
        repeat_interval = "4h"
      }
      receivers = [{
        name = "email"
        sns_configs = [{
          topic_arn = aws_sns_topic.alerts.arn
          sigv4     = { region = var.region }
          subject   = "[transaction-aggregation] {{ .CommonLabels.alertname }} ({{ .Status }})"
        }]
      }]
      inhibit_rules = [
        {
          source_match = { alertname = "ServiceDown" }
          target_match = { severity = "warning" }
          equal        = ["job"]
        },
        {
          source_match = { alertname = "ConsumerLagCritical" }
          target_match = { alertname = "ConsumerLagBehind" }
        },
      ]
    })
  })

  depends_on = [aws_sns_topic_policy.alerts]
}

# --- Collector: ADOT plus the two exporters the alert rules rely on, as one small task ---

resource "aws_iam_role" "collector" {
  name               = "${local.name}-collector"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
}

resource "aws_iam_role_policy" "collector_amp" {
  name = "amp-remote-write"
  role = aws_iam_role.collector.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = ["aps:RemoteWrite"]
      Resource = aws_prometheus_workspace.this.arn
    }]
  })
}

locals {
  collector_log = {
    logDriver = "awslogs"
    options = {
      awslogs-group         = aws_cloudwatch_log_group.service["collector"].name
      awslogs-region        = var.region
      awslogs-stream-prefix = "collector"
    }
  }
}

resource "aws_ecs_task_definition" "collector" {
  family                   = "${local.name}-collector"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.collector.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([
    {
      name      = "adot"
      image     = "public.ecr.aws/aws-observability/aws-otel-collector:v0.49.0"
      essential = true
      environment = [{
        name = "AOT_CONFIG_CONTENT"
        value = templatefile("${path.module}/collector.yaml.tftpl", {
          region           = var.region
          remote_write_url = "${aws_prometheus_workspace.this.prometheus_endpoint}api/v1/remote_write"
          api_dns          = local.api_dns
          worker_dns       = local.worker_dns
        })
      }]
      logConfiguration = local.collector_log
    },
    {
      # Consumer lag as the brokers see it, so lag is reported even while the worker is down.
      name      = "kafka-exporter"
      image     = "danielqsj/kafka-exporter:v1.8.0"
      essential = false
      command = concat(
        [for broker in split(",", aws_msk_cluster.this.bootstrap_brokers_tls) : "--kafka.server=${broker}"],
        # Encrypted, but the image has no CA bundle to verify MSK's certificate with. It only reads offsets.
        ["--tls.enabled", "--tls.insecure-skip-tls-verify"],
      )
      logConfiguration = local.collector_log
    },
    {
      # Probes the services' health endpoints (the default config has the http_2xx module).
      name             = "blackbox-exporter"
      image            = "prom/blackbox-exporter:v0.25.0"
      essential        = false
      logConfiguration = local.collector_log
    },
  ])
}

resource "aws_ecs_service" "collector" {
  name            = "metrics-collector"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.collector.arn
  desired_count   = 1
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.collector.id]
    assign_public_ip = true
  }
}

# --- Load balancer health, independent of the metrics pipeline ---

resource "aws_cloudwatch_metric_alarm" "api_unhealthy" {
  alarm_name          = "${local.name}-api-unhealthy"
  alarm_description   = "No healthy API task behind the load balancer"
  namespace           = "AWS/ApplicationELB"
  metric_name         = "HealthyHostCount"
  dimensions          = { LoadBalancer = aws_lb.api.arn_suffix, TargetGroup = aws_lb_target_group.api.arn_suffix }
  statistic           = "Minimum"
  period              = 60
  evaluation_periods  = 3
  comparison_operator = "LessThanThreshold"
  threshold           = 1
  treat_missing_data  = "breaching"
  alarm_actions       = [aws_sns_topic.alerts.arn]
  ok_actions          = [aws_sns_topic.alerts.arn]
}

# --- Amazon Managed Grafana (needs IAM Identity Center enabled in the account) ---

resource "aws_iam_role" "grafana" {
  count = var.enable_managed_grafana ? 1 : 0
  name  = "${local.name}-grafana"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "grafana.amazonaws.com" }
      Action    = "sts:AssumeRole"
      Condition = { StringEquals = { "aws:SourceAccount" = local.account_id } }
    }]
  })
}

resource "aws_iam_role_policy_attachment" "grafana" {
  for_each = var.enable_managed_grafana ? toset([
    "arn:aws:iam::aws:policy/AmazonPrometheusQueryAccess",
    "arn:aws:iam::aws:policy/CloudWatchReadOnlyAccess",
  ]) : toset([])
  role       = aws_iam_role.grafana[0].name
  policy_arn = each.value
}

resource "aws_grafana_workspace" "this" {
  count                    = var.enable_managed_grafana ? 1 : 0
  name                     = local.name
  account_access_type      = "CURRENT_ACCOUNT"
  authentication_providers = ["AWS_SSO"]
  permission_type          = "SERVICE_MANAGED"
  role_arn                 = aws_iam_role.grafana[0].arn
  data_sources             = ["PROMETHEUS", "CLOUDWATCH"]
  grafana_version          = var.grafana_version
}

# Lets grafana/ (its own Terraform root) add the data sources and the dashboard through Grafana's API. A token lasts
# at most 30 days, so a new one replaces it on the first apply after 25. It's kept in this root's local state.
resource "aws_grafana_workspace_service_account" "terraform" {
  count        = var.enable_managed_grafana ? 1 : 0
  name         = "terraform"
  grafana_role = "ADMIN"
  workspace_id = aws_grafana_workspace.this[0].id
}

resource "time_rotating" "grafana_token" {
  count         = var.enable_managed_grafana ? 1 : 0
  rotation_days = 25
}

resource "aws_grafana_workspace_service_account_token" "terraform" {
  count              = var.enable_managed_grafana ? 1 : 0
  name               = "terraform-${time_rotating.grafana_token[0].unix}"
  service_account_id = aws_grafana_workspace_service_account.terraform[0].service_account_id
  workspace_id       = aws_grafana_workspace.this[0].id
  seconds_to_live    = 30 * 24 * 3600
}

resource "aws_grafana_role_association" "admins" {
  count        = var.enable_managed_grafana && length(var.grafana_admin_user_ids) > 0 ? 1 : 0
  role         = "ADMIN"
  user_ids     = var.grafana_admin_user_ids
  workspace_id = aws_grafana_workspace.this[0].id
}

# --- Cost guardrail ---

resource "aws_budgets_budget" "monthly" {
  name         = "${local.name}-monthly"
  budget_type  = "COST"
  limit_amount = tostring(var.monthly_budget_usd)
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  dynamic "notification" {
    for_each = [50, 80, 100]
    content {
      comparison_operator        = "GREATER_THAN"
      threshold                  = notification.value
      threshold_type             = "PERCENTAGE"
      notification_type          = "ACTUAL"
      subscriber_email_addresses = [var.alert_email]
    }
  }

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 100
    threshold_type             = "PERCENTAGE"
    notification_type          = "FORECASTED"
    subscriber_email_addresses = [var.alert_email]
  }
}
