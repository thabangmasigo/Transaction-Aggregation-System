# Postgres (RDS) and the files bucket (S3). Kafka is in kafka.tf.

# --- The master database user's password: generated per apply but only stored in SSM when its version
# (secret_versions["db-password"]) changes. The database takes it from SSM, not from the generator, so the two always
# match, even when they're created by different applies (e.g. a deploy that failed after creating the parameter).
# Write-only arguments keep it out of the Terraform state. Only db-setup (db-setup.tf) logs in with it (and
# administration, through the tunnel); its description predates that and is kept as it is, see below. ---
#
# Changing anything else about these parameters (description, type, ...) without increasing the version fails the
# apply: the provider puts the parameter again but sends the write-only value only when the version changes, so SSM
# gets an empty value. Make such a change together with a version increase (which also rotates the secret).

ephemeral "random_password" "db" {
  length  = 32
  special = false
}

resource "aws_ssm_parameter" "db_password" {
  name             = "/${local.name}/db-password"
  description      = "Postgres password for the transactions user; injected into the services as DB_PASSWORD"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.db.result
  value_wo_version = var.secret_versions["db-password"]
}

# --- Each service's own database user (postgres/setup/ creates them and sets their passwords), named like the schema
# it owns. Generated and stored the same way, versions in secret_versions["db-<user>-password"] (and the same caveat:
# change their other attributes only with a version increase). ---

ephemeral "random_password" "db_user" {
  for_each = local.db_users
  length   = 32
  special  = false
}

resource "aws_ssm_parameter" "db_user_password" {
  for_each         = local.db_users
  name             = "/${local.name}/db/${each.key}-password"
  description      = "Postgres password for the ${each.key} user (${each.value}); injected as its DB_PASSWORD"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.db_user[each.key].result
  value_wo_version = var.secret_versions["db-${replace(each.key, "_", "-")}-password"]
}

# Read back after it's written (it depends on the parameter), only for the database's password.
ephemeral "aws_ssm_parameter" "db_password" {
  arn             = aws_ssm_parameter.db_password.arn
  with_decryption = true
}

# --- RDS PostgreSQL: the smallest instance, single-AZ (PoC). The services share it, each with its own schema and
# user. ---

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
  password_wo         = ephemeral.aws_ssm_parameter.db_password.value
  password_wo_version = var.secret_versions["db-password"]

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
