# Grafana, self-hosted (Amazon Managed Grafana isn't available on the AWS free plan): one small ECS task reading
# Amazon Managed Service for Prometheus with its task role (SigV4), behind the load balancer at /grafana, so only
# allowed_cidrs reach it. It keeps no state: the data sources and the dashboards in observability/grafana/dashboards
# are provisioned from files, which a first container copies from S3 before Grafana starts. Changing them deploys a
# new task. As locally, anyone who can reach it can view; sign in as admin to change things (UI edits don't last).

locals {
  grafana_dashboards_dir = "${path.module}/../observability/grafana/dashboards"
  grafana_dashboards     = fileset(local.grafana_dashboards_dir, "*.json")

  grafana_files = {
    "provisioning/datasources/datasources.yml" = yamlencode({
      apiVersion = 1
      datasources = [
        {
          # uid "prometheus": the dashboard refers to its data source by this uid, as locally.
          name      = "Prometheus"
          uid       = "prometheus"
          type      = "prometheus"
          access    = "proxy"
          url       = trimsuffix(aws_prometheus_workspace.this.prometheus_endpoint, "/")
          isDefault = true
          editable  = false
          jsonData = {
            httpMethod = "POST"
            sigV4Auth  = true
            # The AWS SDK's default chain: the task role.
            sigV4AuthType = "default"
            sigV4Region   = var.region
          }
        },
        {
          # The load balancer, RDS, ECS and the worker's lag in CloudWatch.
          name     = "CloudWatch"
          uid      = "cloudwatch"
          type     = "cloudwatch"
          editable = false
          jsonData = {
            authType      = "default"
            defaultRegion = var.region
          }
        },
      ]
    })
    "provisioning/dashboards/dashboards.yml" = yamlencode({
      apiVersion = 1
      providers = [{
        name           = "transaction-aggregation"
        folder         = "Transaction Aggregation"
        type           = "file"
        allowUiUpdates = false
        options        = { path = "/config/dashboards" }
      }]
    })
  }

  # Changes when any provisioned file does, so a new task picks them up.
  grafana_config_version = sha1(join("", concat(
    [for path, content in local.grafana_files : sha1(content)],
    [for dashboard in local.grafana_dashboards : filesha1("${local.grafana_dashboards_dir}/${dashboard}")],
  )))
}

resource "aws_s3_bucket" "config" {
  bucket        = "${local.name}-config-${local.account_id}"
  force_destroy = true
}

resource "aws_s3_bucket_public_access_block" "config" {
  bucket                  = aws_s3_bucket.config.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_object" "grafana" {
  for_each     = local.grafana_files
  bucket       = aws_s3_bucket.config.id
  key          = "grafana/${each.key}"
  content      = each.value
  content_type = "application/yaml"
}

resource "aws_s3_object" "grafana_dashboard" {
  for_each     = local.grafana_dashboards
  bucket       = aws_s3_bucket.config.id
  key          = "grafana/dashboards/${each.value}"
  source       = "${local.grafana_dashboards_dir}/${each.value}"
  source_hash  = filesha1("${local.grafana_dashboards_dir}/${each.value}")
  content_type = "application/json"
}

# Admin password: generated, kept only in SSM Parameter Store (write-only, never in the Terraform state).
# Read it with: aws ssm get-parameter --with-decryption --name <grafana_admin_password_parameter output>
ephemeral "random_password" "grafana_admin" {
  length  = 24
  special = false
}

resource "aws_ssm_parameter" "grafana_admin_password" {
  name             = "/${local.name}/grafana-admin-password"
  description      = "Grafana admin password"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.grafana_admin.result
  value_wo_version = var.secret_versions["grafana-admin-password"]
}

# Grafana's own AWS access: read its files, query Managed Prometheus and CloudWatch.
resource "aws_iam_role" "grafana" {
  name               = "${local.name}-grafana"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
}

resource "aws_iam_role_policy_attachment" "grafana" {
  for_each = toset([
    "arn:aws:iam::aws:policy/AmazonPrometheusQueryAccess",
    "arn:aws:iam::aws:policy/CloudWatchReadOnlyAccess",
  ])
  role       = aws_iam_role.grafana.name
  policy_arn = each.value
}

resource "aws_iam_role_policy" "grafana_config" {
  name = "config-files"
  role = aws_iam_role.grafana.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = "${aws_s3_bucket.config.arn}/grafana/*"
      },
      {
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = aws_s3_bucket.config.arn
        Condition = { StringLike = { "s3:prefix" = ["grafana/*", "grafana"] } }
      },
    ]
  })
}

resource "aws_lb_target_group" "grafana" {
  name                 = "${local.name}-grafana"
  vpc_id               = aws_vpc.this.id
  target_type          = "ip"
  protocol             = "HTTP"
  port                 = 3000
  deregistration_delay = 15

  health_check {
    path    = "/grafana/api/health"
    matcher = "200"
  }
}

resource "aws_lb_listener_rule" "grafana" {
  listener_arn = local.public_listener_arn
  priority     = 10

  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.grafana.arn
  }

  condition {
    path_pattern {
      values = ["/grafana", "/grafana/*"]
    }
  }
}

resource "aws_ecs_task_definition" "grafana" {
  family                   = "${local.name}-grafana"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.grafana.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  volume {
    name = "config"
  }

  container_definitions = jsonencode([
    {
      name             = "config"
      image            = "amazon/aws-cli:2.40.0"
      essential        = false
      command          = ["s3", "sync", "s3://${aws_s3_bucket.config.bucket}/grafana", "/config"]
      mountPoints      = [{ sourceVolume = "config", containerPath = "/config" }]
      logConfiguration = local.grafana_log
    },
    {
      name         = "grafana"
      image        = "grafana/grafana:11.4.0"
      essential    = true
      portMappings = [{ containerPort = 3000, protocol = "tcp" }]
      dependsOn    = [{ containerName = "config", condition = "SUCCESS" }]
      mountPoints  = [{ sourceVolume = "config", containerPath = "/config", readOnly = true }]
      environment = [
        { name = "GF_PATHS_PROVISIONING", value = "/config/provisioning" },
        { name = "GF_SERVER_ROOT_URL", value = "${local.public_url}/grafana/" },
        { name = "GF_SERVER_SERVE_FROM_SUB_PATH", value = "true" },
        { name = "GF_AUTH_SIGV4_AUTH_ENABLED", value = "true" },
        { name = "GF_AUTH_ANONYMOUS_ENABLED", value = "true" },
        { name = "GF_AUTH_ANONYMOUS_ORG_ROLE", value = "Viewer" },
        { name = "GF_DASHBOARDS_DEFAULT_HOME_DASHBOARD_PATH", value = "/config/dashboards/transaction-aggregation.json" },
        { name = "CONFIG_VERSION", value = local.grafana_config_version },
      ]
      secrets = [
        { name = "GF_SECURITY_ADMIN_PASSWORD", valueFrom = aws_ssm_parameter.grafana_admin_password.arn },
      ]
      logConfiguration = local.grafana_log
    },
  ])

  depends_on = [aws_s3_object.grafana, aws_s3_object.grafana_dashboard]
}

locals {
  grafana_log = {
    logDriver = "awslogs"
    options = {
      awslogs-group         = aws_cloudwatch_log_group.service["grafana"].name
      awslogs-region        = var.region
      awslogs-stream-prefix = "grafana"
    }
  }
}

resource "aws_ecs_service" "grafana" {
  name                              = "grafana"
  cluster                           = aws_ecs_cluster.this.id
  task_definition                   = aws_ecs_task_definition.grafana.arn
  desired_count                     = 1
  launch_type                       = "FARGATE"
  health_check_grace_period_seconds = 60

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.grafana.id]
    assign_public_ip = true
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.grafana.arn
    container_name   = "grafana"
    container_port   = 3000
  }

  depends_on = [aws_lb_listener_rule.grafana]
}
