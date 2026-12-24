# Keycloak: users and login for the demo UI (OpenID Connect), self-hosted as one ECS task behind the load balancer at
# /auth. Its data lives in the RDS database, schema keycloak (created by a first container). The realm, with the
# gateway's client and the demo users, is imported from keycloak/ on the first start only (later starts keep what's
# there, so edits made in the admin console last); its secrets are generated into SSM Parameter Store.
#
# Admin console: <public URL>/auth/admin, user admin, password in the keycloak_secret_parameters output's
# keycloak-admin-password.

locals {
  keycloak_dns            = "keycloak.${local.namespace}"
  keycloak_public_realm   = "${local.public_url}/auth/realms/transaction-aggregation"
  keycloak_internal_realm = "http://${local.keycloak_dns}:8080/auth/realms/transaction-aggregation"
  keycloak_realm_file     = "${path.module}/../keycloak/realm-transaction-aggregation.json"

  keycloak_secrets = toset(["keycloak-admin-password", "gateway-client-secret", "demo-user-password", "demo-admin-password"])
}

# Generated once and kept only in SSM (write-only, never in the Terraform state).
ephemeral "random_password" "keycloak" {
  for_each = local.keycloak_secrets
  length   = 24
  special  = false
}

resource "aws_ssm_parameter" "keycloak" {
  for_each         = local.keycloak_secrets
  name             = "/${local.name}/${each.key}"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.keycloak[each.key].result
  value_wo_version = 1
}

resource "aws_s3_object" "keycloak_realm" {
  bucket       = aws_s3_bucket.config.id
  key          = "keycloak/import/realm-transaction-aggregation.json"
  source       = local.keycloak_realm_file
  source_hash  = filesha1(local.keycloak_realm_file)
  content_type = "application/json"
}

resource "aws_iam_role" "keycloak" {
  name               = "${local.name}-keycloak"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
}

resource "aws_iam_role_policy" "keycloak_realm" {
  name = "realm-file"
  role = aws_iam_role.keycloak.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = "${aws_s3_bucket.config.arn}/keycloak/*"
      },
      {
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = aws_s3_bucket.config.arn
        Condition = { StringLike = { "s3:prefix" = ["keycloak/*", "keycloak"] } }
      },
    ]
  })
}

resource "aws_lb_target_group" "keycloak" {
  name                 = "${local.name}-keycloak"
  vpc_id               = aws_vpc.this.id
  target_type          = "ip"
  protocol             = "HTTP"
  port                 = 8080
  deregistration_delay = 15

  # Keycloak's management port, which the load balancer doesn't route users to.
  health_check {
    path    = "/auth/health/ready"
    port    = "9000"
    matcher = "200"
  }
}

resource "aws_lb_listener_rule" "keycloak" {
  listener_arn = local.public_listener_arn
  priority     = 5

  action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.keycloak.arn
  }

  condition {
    path_pattern {
      values = ["/auth", "/auth/*"]
    }
  }
}

locals {
  keycloak_log = {
    logDriver = "awslogs"
    options = {
      awslogs-group         = aws_cloudwatch_log_group.service["keycloak"].name
      awslogs-region        = var.region
      awslogs-stream-prefix = "keycloak"
    }
  }
}

resource "aws_ecs_task_definition" "keycloak" {
  family                   = "${local.name}-keycloak"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 512
  memory                   = 1024
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.keycloak.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  volume {
    name = "import"
  }

  container_definitions = jsonencode([
    {
      # Keycloak's tables go in their own schema of the shared database, which must exist first.
      name      = "schema"
      image     = "postgres:17"
      essential = false
      command   = ["psql", "-v", "ON_ERROR_STOP=1", "-c", "CREATE SCHEMA IF NOT EXISTS keycloak"]
      environment = [
        { name = "PGHOST", value = aws_db_instance.this.address },
        { name = "PGDATABASE", value = local.db_name },
        { name = "PGUSER", value = local.db_username },
        { name = "PGSSLMODE", value = "require" },
      ]
      secrets          = [{ name = "PGPASSWORD", valueFrom = aws_ssm_parameter.db_password.arn }]
      logConfiguration = local.keycloak_log
    },
    {
      name             = "realm"
      image            = "amazon/aws-cli:2.40.0"
      essential        = false
      command          = ["s3", "sync", "s3://${aws_s3_bucket.config.bucket}/keycloak/import", "/import"]
      mountPoints      = [{ sourceVolume = "import", containerPath = "/import" }]
      logConfiguration = local.keycloak_log
    },
    {
      name      = "keycloak"
      image     = "quay.io/keycloak/keycloak:26.8.3"
      essential = true
      command   = ["start", "--import-realm"]
      dependsOn = [
        { containerName = "schema", condition = "SUCCESS" },
        { containerName = "realm", condition = "SUCCESS" },
      ]
      portMappings = [
        { containerPort = 8080, protocol = "tcp" },
        { containerPort = 9000, protocol = "tcp" },
      ]
      mountPoints = [{ sourceVolume = "import", containerPath = "/opt/keycloak/data/import", readOnly = true }]
      environment = [
        { name = "KC_DB", value = "postgres" },
        { name = "KC_DB_URL", value = "jdbc:postgresql://${aws_db_instance.this.endpoint}/${local.db_name}" },
        { name = "KC_DB_USERNAME", value = local.db_username },
        { name = "KC_DB_SCHEMA", value = "keycloak" },
        # Within the database's connection budget (see the pool size in config-repo/application-aws.yml).
        { name = "KC_DB_POOL_MAX_SIZE", value = "8" },
        # Behind the load balancer at /auth: browsers use the public address, the gateway and the worker the
        # internal one (back channel), and tokens name the public one.
        { name = "KC_HTTP_ENABLED", value = "true" },
        { name = "KC_HTTP_RELATIVE_PATH", value = "/auth" },
        { name = "KC_HOSTNAME", value = "${local.public_url}/auth" },
        { name = "KC_HOSTNAME_BACKCHANNEL_DYNAMIC", value = "true" },
        { name = "KC_PROXY_HEADERS", value = "xforwarded" },
        { name = "KC_HEALTH_ENABLED", value = "true" },
        { name = "KC_BOOTSTRAP_ADMIN_USERNAME", value = "admin" },
        # Used by the realm file (keycloak/realm-transaction-aggregation.json).
        { name = "GATEWAY_URL", value = local.public_url },
        # Without a domain the demo is plain HTTP, which Keycloak otherwise refuses for public addresses.
        { name = "KC_REALM_SSL_REQUIRED", value = local.https ? "external" : "none" },
      ]
      secrets = [
        { name = "KC_DB_PASSWORD", valueFrom = aws_ssm_parameter.db_password.arn },
        { name = "KC_BOOTSTRAP_ADMIN_PASSWORD", valueFrom = aws_ssm_parameter.keycloak["keycloak-admin-password"].arn },
        { name = "GATEWAY_CLIENT_SECRET", valueFrom = aws_ssm_parameter.keycloak["gateway-client-secret"].arn },
        { name = "DEMO_USER_PASSWORD", valueFrom = aws_ssm_parameter.keycloak["demo-user-password"].arn },
        { name = "DEMO_ADMIN_PASSWORD", valueFrom = aws_ssm_parameter.keycloak["demo-admin-password"].arn },
      ]
      logConfiguration = local.keycloak_log
    },
  ])

  depends_on = [aws_s3_object.keycloak_realm]
}

resource "aws_ecs_service" "keycloak" {
  name            = "keycloak"
  cluster         = aws_ecs_cluster.this.id
  task_definition = aws_ecs_task_definition.keycloak.arn
  desired_count   = 1
  launch_type     = "FARGATE"

  # Keycloak builds itself on first start, which takes a few minutes on half a vCPU.
  health_check_grace_period_seconds = 300

  network_configuration {
    subnets          = aws_subnet.public[*].id
    security_groups  = [aws_security_group.keycloak.id]
    assign_public_ip = true
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.keycloak.arn
    container_name   = "keycloak"
    container_port   = 8080
  }

  service_registries {
    registry_arn = aws_service_discovery_service.service["keycloak"].arn
  }

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  depends_on = [aws_lb_listener_rule.keycloak]
}
