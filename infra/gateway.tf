# The gateway: what users reach through the load balancer (its default route). It serves the demo UI, signs users in
# with Keycloak (keycloak.tf), and proxies the file API to the worker and the aggregation API to the API with the
# user's access token. Its sessions are in the RDS database (schema gateway), so it scales out.

resource "aws_lb_target_group" "gateway" {
  name                 = "${local.name}-gateway"
  vpc_id               = aws_vpc.this.id
  target_type          = "ip"
  protocol             = "HTTP"
  port                 = 8000
  deregistration_delay = 30

  # The actuator runs on its own port, which the load balancer doesn't route users to.
  health_check {
    path                = "/actuator/health"
    port                = "8001"
    matcher             = "200"
    interval            = 15
    healthy_threshold   = 2
    unhealthy_threshold = 3
  }
}

resource "aws_ecs_task_definition" "gateway" {
  family                   = "${local.name}-gateway"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 512
  memory                   = 1024
  execution_role_arn       = aws_iam_role.execution.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([{
    name      = "gateway"
    image     = "${local.ecr["transaction-aggregation-gateway"]}:${var.release}"
    essential = true
    portMappings = [
      { containerPort = 8000, protocol = "tcp" },
      { containerPort = 8001, protocol = "tcp" },
    ]
    environment = concat(local.db_environment, [
      { name = "KEYCLOAK_PUBLIC_URL", value = local.keycloak_public_realm },
      { name = "KEYCLOAK_INTERNAL_URL", value = local.keycloak_internal_realm },
      { name = "WORKER_URL", value = "http://${local.worker_dns}:8081" },
      { name = "API_URL", value = "http://${local.api_dns}:8080" },
      # The session cookie only over HTTPS, when there's a domain.
      { name = "SESSION_COOKIE_SECURE", value = tostring(local.https) },
    ])
    secrets = concat(local.db_secrets, [
      { name = "GATEWAY_CLIENT_SECRET", valueFrom = aws_ssm_parameter.keycloak["gateway-client-secret"].arn },
    ])
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.service["gateway"].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "gateway"
      }
    }
  }])
}

resource "aws_ecs_service" "gateway" {
  name            = "transaction-aggregation-gateway"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.gateway.arn
  desired_count   = var.gateway_min_tasks
  launch_type     = "FARGATE"

  # Spring Boot takes a while to start on half a vCPU.
  health_check_grace_period_seconds = 120

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.gateway.id]
    assign_public_ip = true
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.gateway.arn
    container_name   = "gateway"
    container_port   = 8000
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  lifecycle {
    # Autoscaling owns the task count.
    ignore_changes = [desired_count]
  }

  depends_on = [aws_lb_listener.http, aws_lb_listener.https]
}

# --- Autoscaling: on CPU and on requests per task ---

resource "aws_appautoscaling_target" "gateway" {
  service_namespace  = "ecs"
  resource_id        = "service/${aws_ecs_cluster.this.name}/${aws_ecs_service.gateway.name}"
  scalable_dimension = "ecs:service:DesiredCount"
  min_capacity       = var.gateway_min_tasks
  max_capacity       = var.gateway_max_tasks
}

resource "aws_appautoscaling_policy" "gateway_cpu" {
  name               = "cpu"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.gateway.service_namespace
  resource_id        = aws_appautoscaling_target.gateway.resource_id
  scalable_dimension = aws_appautoscaling_target.gateway.scalable_dimension

  target_tracking_scaling_policy_configuration {
    target_value       = 60
    scale_out_cooldown = 60
    scale_in_cooldown  = 300
    predefined_metric_specification {
      predefined_metric_type = "ECSServiceAverageCPUUtilization"
    }
  }
}

resource "aws_appautoscaling_policy" "gateway_requests" {
  name               = "requests"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.gateway.service_namespace
  resource_id        = aws_appautoscaling_target.gateway.resource_id
  scalable_dimension = aws_appautoscaling_target.gateway.scalable_dimension

  target_tracking_scaling_policy_configuration {
    # Requests per task per minute.
    target_value       = 1000
    scale_out_cooldown = 60
    scale_in_cooldown  = 300
    predefined_metric_specification {
      predefined_metric_type = "ALBRequestCountPerTarget"
      resource_label         = "${aws_lb.api.arn_suffix}/${aws_lb_target_group.gateway.arn_suffix}"
    }
  }
}
