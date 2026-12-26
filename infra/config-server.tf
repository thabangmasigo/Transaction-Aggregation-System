# The config server: serves the API's, the worker's and the gateway's deployment settings (config-repo/ on main, profile
# aws), which they read at startup. Inside the VPC only (Cloud Map name config-server); it fetches the repository from
# GitHub. Quiet, so the smallest Fargate task and no autoscaling.

resource "aws_ecs_task_definition" "config_server" {
  family                   = "${local.name}-config-server"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.execution.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  container_definitions = jsonencode([{
    name      = "config-server"
    image     = "${local.ecr["transaction-aggregation-config-server"]}:${var.release}"
    essential = true
    portMappings = [
      { containerPort = 8888, protocol = "tcp" },
      { containerPort = 8889, protocol = "tcp" },
    ]
    # Its own settings (the repository, the folder, the branch) are baked into its application.yml.
    healthCheck = {
      command     = ["CMD-SHELL", "bash -c 'exec 3<>/dev/tcp/127.0.0.1/8889 && printf \"GET /actuator/health/readiness HTTP/1.0\\r\\n\\r\\n\" >&3 && grep -q UP <&3'"]
      interval    = 15
      timeout     = 5
      retries     = 3
      startPeriod = 120
    }
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.service["config-server"].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "config-server"
      }
    }
  }])
}

resource "aws_ecs_service" "config_server" {
  name            = "transaction-aggregation-config-server"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.config_server.arn
  desired_count   = 1
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.config_server.id]
    assign_public_ip = true
  }

  service_registries {
    registry_arn = aws_service_discovery_service.service["config"].arn
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }
}
