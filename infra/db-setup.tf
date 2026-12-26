# db-setup: gives each service its own database user, owning only its schema, and sets their passwords from SSM
# (postgres/setup/, the same script Docker Compose runs locally). The only thing that logs in as the master user.
#
# A one-off ECS task, run during the apply (terraform_data.db_setup, by scripts/run-db-setup.sh with the AWS CLI)
# before the services that use the database are deployed. It runs again whenever the script, a password, the task or
# the database changes; it's safe to run again.

# The script, fetched by the task from the config bucket (like Keycloak's realm file).
resource "aws_s3_object" "db_setup" {
  for_each = fileset("${path.module}/../postgres/setup", "*.sql")
  bucket   = aws_s3_bucket.config.id
  key      = "db-setup/${each.value}"
  source   = "${path.module}/../postgres/setup/${each.value}"
  etag     = filemd5("${path.module}/../postgres/setup/${each.value}")
}

resource "aws_iam_role" "db_setup" {
  name               = "${local.name}-db-setup"
  assume_role_policy = data.aws_iam_policy_document.ecs_tasks_assume.json
}

resource "aws_iam_role_policy" "db_setup_files" {
  name = "setup-files"
  role = aws_iam_role.db_setup.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = "${aws_s3_bucket.config.arn}/db-setup/*"
      },
      {
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = aws_s3_bucket.config.arn
        Condition = { StringLike = { "s3:prefix" = ["db-setup/*", "db-setup"] } }
      },
    ]
  })
}

resource "aws_ecs_task_definition" "db_setup" {
  family                   = "${local.name}-db-setup"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = 256
  memory                   = 512
  execution_role_arn       = aws_iam_role.execution.arn
  task_role_arn            = aws_iam_role.db_setup.arn

  runtime_platform {
    operating_system_family = "LINUX"
    cpu_architecture        = "ARM64"
  }

  volume {
    name = "setup"
  }

  container_definitions = jsonencode([
    {
      name             = "files"
      image            = "amazon/aws-cli:2.40.0"
      essential        = false
      command          = ["s3", "sync", "s3://${aws_s3_bucket.config.bucket}/db-setup", "/setup"]
      mountPoints      = [{ sourceVolume = "setup", containerPath = "/setup" }]
      logConfiguration = local.db_setup_log
    },
    {
      name        = "setup"
      image       = "postgres:17"
      essential   = true
      command     = ["psql", "-f", "/setup/setup.sql"]
      dependsOn   = [{ containerName = "files", condition = "SUCCESS" }]
      mountPoints = [{ sourceVolume = "setup", containerPath = "/setup", readOnly = true }]
      environment = [
        { name = "PGHOST", value = aws_db_instance.this.address },
        { name = "PGDATABASE", value = local.db_name },
        { name = "PGUSER", value = local.db_username },
        { name = "PGSSLMODE", value = "require" },
      ]
      # The master password, and each user's (AGGREGATION_DB_PASSWORD, ..., as setup.sql reads them).
      secrets = concat(
        [{ name = "PGPASSWORD", valueFrom = aws_ssm_parameter.db_password.arn }],
        [for user, parameter in aws_ssm_parameter.db_user_password : { name = "${upper(user)}_DB_PASSWORD", valueFrom = parameter.arn }],
      )
      logConfiguration = local.db_setup_log
    },
  ])
}

locals {
  db_setup_log = {
    logDriver = "awslogs"
    options = {
      awslogs-group         = aws_cloudwatch_log_group.service["db-setup"].name
      awslogs-region        = var.region
      awslogs-stream-prefix = "db-setup"
    }
  }
}

resource "terraform_data" "db_setup" {
  # Runs again when any of these change. A new password reaches the database this way (the parameter's version is
  # here; the task reads the value).
  triggers_replace = {
    task_definition = aws_ecs_task_definition.db_setup.arn
    files           = jsonencode({ for key, file in aws_s3_object.db_setup : key => file.etag })
    database        = aws_db_instance.this.resource_id
    passwords = jsonencode({ for name, version in var.secret_versions : name => version
    if name == "db-password" || contains([for user in keys(local.db_users) : "db-${replace(user, "_", "-")}-password"], name) })
  }

  provisioner "local-exec" {
    command = "${path.module}/scripts/run-db-setup.sh"
    environment = {
      AWS_REGION      = var.region
      CLUSTER         = aws_ecs_cluster.this.name
      TASK_DEFINITION = aws_ecs_task_definition.db_setup.arn
      SUBNETS         = join(",", aws_subnet.public[*].id)
      SECURITY_GROUP  = aws_security_group.db_setup.id
      LOG_GROUP       = aws_cloudwatch_log_group.service["db-setup"].name
    }
  }

  # Everything the task needs to run and reach the database.
  depends_on = [
    aws_iam_role_policy.db_setup_files,
    aws_iam_role_policy.execution_secrets,
    aws_vpc_security_group_ingress_rule.service,
    aws_vpc_security_group_egress_rule.all,
  ]
}
