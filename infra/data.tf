# Postgres (RDS), Kafka (MSK) and the files bucket (S3).

# --- Database password: generated per apply but only sent when db_password_version changes. Write-only arguments
# keep it out of the Terraform state. ---

ephemeral "random_password" "db" {
  length  = 32
  special = false
}

resource "aws_ssm_parameter" "db_password" {
  name             = "/${local.name}/db-password"
  description      = "Postgres password for the transactions user; injected into the services as DB_PASSWORD"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.db.result
  value_wo_version = var.db_password_version
}

# --- RDS PostgreSQL: the smallest instance, single-AZ (PoC). Both services share it, each with its own schema. ---

resource "aws_db_subnet_group" "this" {
  name       = local.name
  subnet_ids = aws_subnet.private[*].id
}

resource "aws_db_instance" "this" {
  identifier          = local.name
  engine              = "postgres"
  engine_version      = "17"
  instance_class      = "db.t4g.micro"
  allocated_storage   = 20
  storage_type        = "gp3"
  storage_encrypted   = true
  db_name             = local.db_name
  username            = local.db_username
  password_wo         = ephemeral.random_password.db.result
  password_wo_version = var.db_password_version

  db_subnet_group_name   = aws_db_subnet_group.this.name
  vpc_security_group_ids = [aws_security_group.db.id]
  publicly_accessible    = false
  multi_az               = false

  backup_retention_period      = 1
  performance_insights_enabled = false
  apply_immediately            = true
  # PoC: `terraform destroy` removes it without a snapshot.
  skip_final_snapshot = true
  deletion_protection = false
}

# --- MSK: two small brokers (one per AZ), TLS between clients and brokers, inside the VPC only. ---

resource "aws_msk_configuration" "this" {
  name           = local.name
  kafka_versions = [var.kafka_version]

  # The worker creates its topics with these values (TOPIC_*_REPLICAS / _MIN_ISR); auto-create stays off.
  server_properties = <<-EOT
    auto.create.topics.enable=false
    default.replication.factor=2
    min.insync.replicas=1
  EOT
}

resource "aws_msk_cluster" "this" {
  cluster_name           = local.name
  kafka_version          = var.kafka_version
  number_of_broker_nodes = 2

  broker_node_group_info {
    instance_type   = "kafka.t3.small"
    client_subnets  = aws_subnet.private[*].id
    security_groups = [aws_security_group.msk.id]

    storage_info {
      ebs_storage_info {
        volume_size = 10
      }
    }
  }

  # Reachable only from the worker and collector security groups; TLS without client authentication.
  client_authentication {
    unauthenticated = true
  }

  encryption_info {
    encryption_in_transit {
      client_broker = "TLS"
      in_cluster    = true
    }
  }

  configuration_info {
    arn      = aws_msk_configuration.this.arn
    revision = aws_msk_configuration.this.latest_revision
  }

  # DEFAULT includes per consumer group lag (SumOffsetLag, ...), which scales the worker.
  enhanced_monitoring = "DEFAULT"
}

# --- S3: input files and bad-transactions files ---

resource "aws_s3_bucket" "files" {
  bucket        = "${local.name}-files-${local.account_id}"
  force_destroy = var.force_destroy_bucket
}

resource "aws_s3_bucket_public_access_block" "files" {
  bucket                  = aws_s3_bucket.files.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_ownership_controls" "files" {
  bucket = aws_s3_bucket.files.id
  rule {
    object_ownership = "BucketOwnerEnforced"
  }
}
