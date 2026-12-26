# The API and the ingestion worker on ECS Fargate (ARM64), with autoscaling, and the load balancer. Users come in
# through the gateway (gateway.tf), which signs them in with Keycloak (keycloak.tf); the API and the worker are only
# reachable inside the VPC.

# The image repositories belong to bootstrap/, so images outlive this stack; CI pushes to them.
data "aws_ecr_repository" "service" {
  for_each = toset(["transaction-aggregation-api", "transaction-aggregator-ingestion-worker", "transaction-aggregation-gateway", "transaction-aggregation-config-server"])
  name     = "${local.name}/${each.key}"
}

resource "aws_ecs_cluster" "this" {
  name = local.name

  # Container Insights costs extra per metric; AMP and the services' own metrics cover the PoC.
  setting {
    name  = "containerInsights"
    value = "disabled"
  }
}

resource "aws_cloudwatch_log_group" "service" {
  for_each          = toset(["api", "worker", "collector", "grafana", "kafka", "gateway", "keycloak", "config-server", "db-setup"])
  name              = "/ecs/${local.name}/${each.key}"
  retention_in_days = 7
}

resource "aws_service_discovery_private_dns_namespace" "this" {
  name = local.namespace
  vpc  = aws_vpc.this.id
}

resource "aws_service_discovery_service" "service" {
  for_each = {
    api      = "transaction-aggregation-api"
    worker   = "transaction-aggregator-ingestion-worker"
    keycloak = "keycloak"
    config   = "config-server"
  }
  name = each.value

  dns_config {
    namespace_id   = aws_service_discovery_private_dns_namespace.this.id
    routing_policy = "MULTIVALUE"
    dns_records {
      type = "A"
      ttl  = 10
    }
  }
}

# --- IAM ---

data "aws_iam_policy_document" "ecs_tasks_assume" {
  statement {
    actions = ["sts:AssumeRole"]
    principals {
      type        = "Service"
      identifiers = ["ecs-tasks.amazonaws.com"]
    }
    condition {
      test     = "StringEquals"
      variable = "aws:SourceAccount"
      values   = [local.account_id]
    }
  }
}

# Used by ECS to start tasks: pull images, write logs, read their secrets from SSM.
resource "aws_iam_role" "execution" {
  name               = "${local.name}-execution"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
}

resource "aws_iam_role_policy_attachment" "execution" {
  role       = aws_iam_role.execution.name
  policy_arn = "arn:aws:iam::aws:policy/service-role/AmazonECSTaskExecutionRolePolicy"
}

resource "aws_iam_role_policy" "execution_secrets" {
  name = "db-password"
  role = aws_iam_role.execution.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect = "Allow"
      Action = ["ssm:GetParameters"]
      Resource = concat(
        [aws_ssm_parameter.db_password.arn, aws_ssm_parameter.grafana_admin_password.arn],
        [for parameter in aws_ssm_parameter.keycloak : parameter.arn],
        [for parameter in aws_ssm_parameter.db_user_password : parameter.arn],
      )
    }]
  })
}

# The API's own AWS permissions: none.
resource "aws_iam_role" "api" {
  name               = "${local.name}-api"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
}

# The worker reads input files and writes bad-transactions files. No access keys: the AWS SDK's default credentials
# chain picks this role up.
resource "aws_iam_role" "worker" {
  name               = "${local.name}-worker"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
}

resource "aws_iam_role_policy" "worker_s3" {
  name = "files-bucket"
  role = aws_iam_role.worker.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject"]
        Resource = "${aws_s3_bucket.files.arn}/*"
      },
      {
        Effect   = "Allow"
        Action   = ["s3:ListBucket"]
        Resource = aws_s3_bucket.files.arn
      },
    ]
  })
}

# --- Load balancer: the gateway by default, Keycloak at /auth and Grafana at /grafana ---

# Named "api" from when it fronted the API; renaming it would replace it, and its DNS name with it.
resource "aws_lb" "api" {
  name               = local.name
  load_balancer_type = "application"
  internal           = false
  subnets            = aws_subnet.public[*].id
  security_groups    = [aws_security_group.alb.id]
}

# HTTPS when a domain is set (domain_name): its certificate comes from the bootstrap (ACM, free), HTTP redirects to
# HTTPS, and you point the domain at the load balancer (the dns_record output). Without one, plain HTTP: there's no
# certificate for the load balancer's own name, so access is limited to allowed_cidrs either way.
data "aws_acm_certificate" "this" {
  count       = local.https ? 1 : 0
  domain      = var.domain_name
  statuses    = ["ISSUED"]
  most_recent = true
}

resource "aws_lb_listener" "http" {
  load_balancer_arn = aws_lb.api.arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type             = local.https ? "redirect" : "forward"
    target_group_arn = local.https ? null : aws_lb_target_group.gateway.arn

    dynamic "redirect" {
      for_each = local.https ? [1] : []
      content {
        protocol    = "HTTPS"
        port        = "443"
        status_code = "HTTP_301"
      }
    }
  }
}

resource "aws_lb_listener" "https" {
  count             = local.https ? 1 : 0
  load_balancer_arn = aws_lb.api.arn
  port              = 443
  protocol          = "HTTPS"
  ssl_policy        = "ELBSecurityPolicy-TLS13-1-2-2021-06"
  certificate_arn   = data.aws_acm_certificate.this[0].arn

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.gateway.arn
  }
}

locals {
  # Where the load balancer's routes live: the HTTPS listener with a domain, else the HTTP one.
  public_listener_arn = local.https ? aws_lb_listener.https[0].arn : aws_lb_listener.http.arn
}

# --- Task definitions ---

locals {
  ecr = { for key, repo in data.aws_ecr_repository.service : key => repo.repository_url }

  # The API, the worker and the gateway get only what they need to reach their settings: everything else they use is
  # in their baked-in application.yml or in config-repo/ (profile aws), served by the config server. Don't add other
  # environment variables here; they would override config-repo/ unseen. Secrets come from SSM (secrets).
  config_client_environment = [
    { name = "SPRING_PROFILES_ACTIVE", value = "aws" },
    { name = "CONFIG_SERVER_ENABLED", value = "true" },
    { name = "CONFIG_SERVER_URL", value = "http://${local.config_server_dns}:8888" },
  ]
  # Each service's own database user's password (the username is in config-repo/), referenced there as ${DB_PASSWORD}.
  db_secrets = { for user, service in local.db_users : service => [
    { name = "DB_PASSWORD", valueFrom = aws_ssm_parameter.db_user_password[user].arn },
  ] }
}

resource "aws_ecs_task_definition" "api" {
  family                   = "${local.name}-api"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 512
  memory                   = 1024
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.api.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([{
    name      = "api"
    image     = "${local.ecr["transaction-aggregation-api"]}:${var.release}"
    essential = true
    portMappings = [
      { containerPort = 8080, protocol = "tcp" },
      { containerPort = 8090, protocol = "tcp" },
    ]
    environment = local.config_client_environment
    secrets     = local.db_secrets["transaction-aggregation-api"]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.service["api"].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "api"
      }
    }
  }])
}

resource "aws_ecs_task_definition" "worker" {
  family                   = "${local.name}-worker"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 512
  memory                   = 1024
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.worker.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([{
    name      = "worker"
    image     = "${local.ecr["transaction-aggregator-ingestion-worker"]}:${var.release}"
    essential = true
    portMappings = [
      { containerPort = 8081, protocol = "tcp" },
    ]
    # On scale-in: time to stop at the next record, finish the batch and release the file processing lease.
    stopTimeout = 60
    environment = local.config_client_environment
    secrets     = local.db_secrets["transaction-aggregator-ingestion-worker"]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.service["worker"].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "worker"
      }
    }
  }])
}

# --- Services ---

resource "aws_ecs_service" "api" {
  name            = "transaction-aggregation-api"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.api.arn
  desired_count   = var.api_min_tasks
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.api.id]
    assign_public_ip = true
  }

  service_registries {
    registry_arn = aws_service_discovery_service.service["api"].arn
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  lifecycle {
    # Autoscaling owns the task count.
    ignore_changes = [desired_count]
  }

  # Its settings come from the config server at startup; its database user must exist.
  depends_on = [aws_ecs_service.config_server, terraform_data.db_setup]
}

resource "aws_ecs_service" "worker" {
  name            = "transaction-aggregator-ingestion-worker"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.worker.arn
  desired_count   = var.worker_min_tasks
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.worker.id]
    assign_public_ip = true
  }

  service_registries {
    registry_arn = aws_service_discovery_service.service["worker"].arn
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  lifecycle {
    ignore_changes = [desired_count]
  }

  # The worker calls the API, and creates its topics on Kafka at startup.
  depends_on = [aws_ecs_service.api, aws_ecs_service.config_server, aws_volume_attachment.kafka, terraform_data.db_setup]
}

# --- Autoscaling ---

resource "aws_appautoscaling_target" "api" {
  service_namespace  = "ecs"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.api.name}"
  scalable_dimension = "ecs:service:DesiredCount"
  min_capacity       = var.api_min_tasks
  max_capacity       = var.api_max_tasks
}

resource "aws_appautoscaling_policy" "api_cpu" {
  name               = "cpu"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.api.service_namespace
  resource_id        = aws_appautoscaling_target.api.resource_id
  scalable_dimension = aws_appautoscaling_target.api.scalable_dimension

  target_tracking_scaling_policy_configuration {
    target_value       = 60
    scale_out_cooldown = 60
    scale_in_cooldown  = 300
    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageCPUUtilization"
    }
  }
}

resource "aws_appautoscaling_target" "worker" {
  service_namespace  = "ecs"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.worker.name}"
  scalable_dimension = "ecs:service:DesiredCount"
  min_capacity       = var.worker_min_tasks
  max_capacity       = var.worker_max_tasks
}

# The worker scales on its consumer lag on transaction-events, which the collector publishes to CloudWatch from
# kafka-exporter (see collector.yaml.tftpl): one more task per step while the backlog stays high,
# one fewer once it has been cleared for a while.
resource "aws_appautoscaling_policy" "worker_out" {
  name               = "lag-scale-out"
  policy_type        = "StepScaling"
  service_namespace  = aws_appautoscaling_target.worker.service_namespace
  resource_id        = aws_appautoscaling_target.worker.resource_id
  scalable_dimension = aws_appautoscaling_target.worker.scalable_dimension

  step_scaling_policy_configuration {
    adjustment_type         = "ChangeInCapacity"
    cooldown                = 120
    metric_aggregation_type = "Maximum"

    step_adjustment {
      metric_interval_lower_bound = 0
      scaling_adjustment          = 1
    }
  }
}

resource "aws_appautoscaling_policy" "worker_in" {
  name               = "lag-scale-in"
  policy_type        = "StepScaling"
  service_namespace  = aws_appautoscaling_target.worker.service_namespace
  resource_id        = aws_appautoscaling_target.worker.resource_id
  scalable_dimension = aws_appautoscaling_target.worker.scalable_dimension

  step_scaling_policy_configuration {
    adjustment_type         = "ChangeInCapacity"
    cooldown                = 300
    metric_aggregation_type = "Maximum"

    step_adjustment {
      metric_interval_upper_bound = 0
      scaling_adjustment          = -1
    }
  }
}

locals {
  worker_lag_dimensions = {
    consumergroup = local.worker_group
    topic         = "transaction-events"
  }
}

resource "aws_cloudwatch_metric_alarm" "worker_lag_high" {
  alarm_name          = "${local.name}-worker-lag-high"
  alarm_description   = "Scales the worker out: consumer lag on transaction-events is high"
  namespace           = local.metrics_namespace
  metric_name         = "kafka_consumergroup_lag_sum"
  dimensions          = local.worker_lag_dimensions
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 2
  comparison_operator = "GreaterThanThreshold"
  threshold           = var.worker_scale_out_lag
  treat_missing_data  = "notBreaching"
  alarm_actions       = [aws_appautoscaling_policy.worker_out.arn]
}

resource "aws_cloudwatch_metric_alarm" "worker_lag_low" {
  alarm_name          = "${local.name}-worker-lag-low"
  alarm_description   = "Scales the worker in: consumer lag on transaction-events has stayed low"
  namespace           = local.metrics_namespace
  metric_name         = "kafka_consumergroup_lag_sum"
  dimensions          = local.worker_lag_dimensions
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 10
  comparison_operator = "LessThanThreshold"
  threshold           = var.worker_scale_out_lag / 10
  # No metric (e.g. no traffic at all) counts as low.
  treat_missing_data = "breaching"
  alarm_actions      = [aws_appautoscaling_policy.worker_in.arn]
}
