# Applied once, and kept when the stack (../) is torn down: the image repositories, and the role GitHub Actions
# assumes (OIDC, no stored keys) to push images to them. Costs only image storage.

terraform {
  required_version = ">= 1.11"

  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
  }
}

provider "aws" {
  region = var.region

  default_tags {
    tags = {
      Project   = var.name
      ManagedBy = "terraform"
    }
  }
}

variable "region" {
  description = "Same region as the stack."
  type        = string
  default     = "us-east-1"
}

variable "name" {
  description = "Prefix for resource names; same as the stack's."
  type        = string
  default     = "transaction-aggregation"
}

variable "github_oidc_sub_prefix" {
  description = <<-EOT
    The repository's OIDC subject prefix, as GitHub reports it in `sub_claim_prefix` from
    `curl -s https://api.github.com/repos/<owner>/<repo>/actions/oidc/customization/sub`. Newer repositories use
    immutable subjects, repo:<owner>@<owner id>/<repo>@<repo id>; older ones repo:<owner>/<repo>. Only that
    repository's main branch may push images.
  EOT
  type        = string

  validation {
    condition     = startswith(var.github_oidc_sub_prefix, "repo:")
    error_message = "Starts with repo:, e.g. repo:octo@123/my-repo@456."
  }
}

variable "domain_name" {
  description = "The demo's domain for HTTPS, e.g. demo.example.com (the stack's domain_name). Empty: no certificate."
  type        = string
  default     = ""
}

variable "create_github_oidc_provider" {
  description = "An account has at most one GitHub OIDC provider; set false if it already has one."
  type        = bool
  default     = true
}

locals {
  services = ["transaction-aggregation-api", "transaction-aggregator-ingestion-worker", "transaction-aggregation-gateway", "transaction-aggregation-config-server"]
  oidc_url = "token.actions.githubusercontent.com"
}

data "aws_caller_identity" "current" {}

resource "aws_ecr_repository" "service" {
  for_each = toset(local.services)
  name     = "${var.name}/${each.key}"
  # Tags are release tags (images workflow). Mutable: a PR's draft tag is overwritten by each push to the PR, and a
  # re-run of a workflow pushes the same tag again.
  image_tag_mutability = "MUTABLE"
  force_delete         = true

  image_scanning_configuration {
    scan_on_push = true
  }
}

resource "aws_ecr_lifecycle_policy" "service" {
  for_each   = aws_ecr_repository.service
  repository = each.value.name
  policy = jsonencode({
    rules = [
      {
        rulePriority = 1
        description  = "PR draft images (v<next>-pr.<number>) expire after 14 days"
        selection = {
          tagStatus      = "tagged"
          tagPatternList = ["*-pr.*"]
          countType      = "sinceImagePushed"
          countUnit      = "days"
          countNumber    = 14
        }
        action = { type = "expire" }
      },
      {
        rulePriority = 2
        description  = "Untagged images (tags moved by later pushes) expire after 7 days"
        selection = {
          tagStatus   = "untagged"
          countType   = "sinceImagePushed"
          countUnit   = "days"
          countNumber = 7
        }
        action = { type = "expire" }
      },
      {
        rulePriority = 3
        description  = "Keep the newest 30 release images"
        selection = {
          tagStatus     = "tagged"
          tagPrefixList = ["v"]
          countType     = "imageCountMoreThan"
          countNumber   = 30
        }
        action = { type = "expire" }
      },
    ]
  })
}

# --- GitHub Actions: OIDC federation ---

resource "aws_iam_openid_connect_provider" "github" {
  count          = var.create_github_oidc_provider ? 1 : 0
  url            = "https://${local.oidc_url}"
  client_id_list = ["sts.amazonaws.com"]
}

locals {
  oidc_provider_arn = (var.create_github_oidc_provider
    ? aws_iam_openid_connect_provider.github[0].arn
  : "arn:aws:iam::${data.aws_caller_identity.current.account_id}:oidc-provider/${local.oidc_url}")
}

resource "aws_iam_role" "github_images" {
  name = "${var.name}-github-images"
  # Only this repository's main branch and its pull requests (not from forks, which get no token).
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Federated = local.oidc_provider_arn }
      Action    = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "${local.oidc_url}:aud" = "sts.amazonaws.com"
          "${local.oidc_url}:sub" = [
            "${var.github_oidc_sub_prefix}:ref:refs/heads/main",
            "${var.github_oidc_sub_prefix}:pull_request",
          ]
        }
      }
    }]
  })
}

resource "aws_iam_role_policy" "github_images" {
  name = "push-images"
  role = aws_iam_role.github_images.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["ecr:GetAuthorizationToken"]
        Resource = "*"
      },
      {
        Effect = "Allow"
        Action = [
          "ecr:BatchCheckLayerAvailability",
          "ecr:BatchGetImage",
          "ecr:CompleteLayerUpload",
          "ecr:DescribeImages",
          "ecr:GetDownloadUrlForLayer",
          "ecr:InitiateLayerUpload",
          "ecr:PutImage",
          "ecr:UploadLayerPart",
        ]
        Resource = [for repo in aws_ecr_repository.service : repo.arn]
      },
    ]
  })
}

# --- Terraform in GitHub Actions: state, and the role the deploy workflow runs as ---

# State for the stack (../) and grafana (../grafana), and the saved plans the apply job applies. Private and
# encrypted: plans and state can hold secrets (the Grafana token), so they never go to workflow artifacts, which
# are downloadable from a public repository.
resource "aws_s3_bucket" "state" {
  bucket = "${var.name}-tfstate-${data.aws_caller_identity.current.account_id}"
}

resource "aws_s3_bucket_versioning" "state" {
  bucket = aws_s3_bucket.state.id
  versioning_configuration {
    status = "Enabled"
  }
}

resource "aws_s3_bucket_public_access_block" "state" {
  bucket                  = aws_s3_bucket.state.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_bucket_lifecycle_configuration" "state" {
  bucket = aws_s3_bucket.state.id

  rule {
    id     = "saved-plans"
    status = "Enabled"
    filter {
      prefix = "plans/"
    }
    expiration {
      days = 7
    }
    noncurrent_version_expiration {
      noncurrent_days = 1
    }
  }

  rule {
    id     = "old-state-versions"
    status = "Enabled"
    filter {}
    noncurrent_version_expiration {
      noncurrent_days = 30
    }
  }
}

# Main's runs: the plan job runs on main without an environment; the apply job runs in the "aws" environment, which
# waits for someone to approve it. Administrator access, because the stack creates IAM roles, networking, MSK, RDS and more (a
# PoC trade-off; production would scope this down and add a permissions boundary).
resource "aws_iam_role" "github_terraform" {
  name = "${var.name}-github-terraform"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Federated = local.oidc_provider_arn }
      Action    = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "${local.oidc_url}:aud" = "sts.amazonaws.com"
          "${local.oidc_url}:sub" = [
            "${var.github_oidc_sub_prefix}:ref:refs/heads/main",
            "${var.github_oidc_sub_prefix}:environment:aws",
          ]
        }
      }
    }]
  })
}

resource "aws_iam_role_policy_attachment" "github_terraform" {
  role       = aws_iam_role.github_terraform.name
  policy_arn = "arn:aws:iam::aws:policy/AdministratorAccess"
}

# Plans for pull requests and other branches: read-only, so they can show what would change but never change
# anything. They plan without the state lock (which would need writing to the state bucket) and save no plan; only
# main's runs can apply. Pull requests from forks get no OIDC token from GitHub, so they can't use it at all.
resource "aws_iam_role" "github_terraform_plan" {
  name = "${var.name}-github-terraform-plan"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Federated = local.oidc_provider_arn }
      Action    = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = { "${local.oidc_url}:aud" = "sts.amazonaws.com" }
        StringLike = {
          "${local.oidc_url}:sub" = [
            "${var.github_oidc_sub_prefix}:pull_request",
            "${var.github_oidc_sub_prefix}:ref:refs/heads/*",
          ]
        }
      }
    }]
  })
}

resource "aws_iam_role_policy_attachment" "github_terraform_plan" {
  role       = aws_iam_role.github_terraform_plan.name
  policy_arn = "arn:aws:iam::aws:policy/ReadOnlyAccess"
}

# --- HTTPS certificate (ACM, free) for the demo's domain ---

# Here rather than in the stack: it's issued once and kept when the stack is torn down. Its DNS is elsewhere, so add
# the validation record (the certificate_validation_record output) at your DNS provider once; ACM then issues it and
# renews it by itself while the record stays. The stack looks it up by domain.
resource "aws_acm_certificate" "demo" {
  count             = var.domain_name != "" ? 1 : 0
  domain_name       = var.domain_name
  validation_method = "DNS"

  lifecycle {
    create_before_destroy = true
  }
}

output "certificate_validation_record" {
  description = "Add this CNAME at your DNS provider; the certificate is issued a few minutes later."
  value = var.domain_name != "" ? {
    for option in aws_acm_certificate.demo[0].domain_validation_options : option.domain_name => {
      name  = option.resource_record_name
      type  = option.resource_record_type
      value = option.resource_record_value
    }
  } : null
}

output "certificate_status" {
  description = "PENDING_VALIDATION until the record is found, then ISSUED (re-run `terraform apply` or `terraform refresh` to update)."
  value       = var.domain_name != "" ? aws_acm_certificate.demo[0].status : null
}

# --- For the GitHub repository's Actions variables ---

output "AWS_ROLE_ARN" {
  value = aws_iam_role.github_images.arn
}

output "AWS_TERRAFORM_ROLE_ARN" {
  value = aws_iam_role.github_terraform.arn
}

output "AWS_TERRAFORM_PLAN_ROLE_ARN" {
  value = aws_iam_role.github_terraform_plan.arn
}

output "TF_STATE_BUCKET" {
  value = aws_s3_bucket.state.bucket
}

output "AWS_REGION" {
  value = var.region
}

output "ECR_REPOSITORY_PREFIX" {
  value = var.name
}
