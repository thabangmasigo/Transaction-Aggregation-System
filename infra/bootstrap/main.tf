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

variable "create_github_oidc_provider" {
  description = "An account has at most one GitHub OIDC provider; set false if it already has one."
  type        = bool
  default     = true
}

locals {
  services = ["transaction-aggregation-api", "transaction-aggregator-ingestion-worker"]
  oidc_url = "token.actions.githubusercontent.com"
}

data "aws_caller_identity" "current" {}

resource "aws_ecr_repository" "service" {
  for_each = toset(local.services)
  name     = "${var.name}/${each.key}"
  # Tags are commit SHAs; mutable so a re-run of the same commit's workflow can push again.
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
    rules = [{
      rulePriority = 1
      description  = "Keep the last 10 images"
      selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = 10 }
      action       = { type = "expire" }
    }]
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
  # Only workflows on this repository's main branch.
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Federated = local.oidc_provider_arn }
      Action    = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "${local.oidc_url}:aud" = "sts.amazonaws.com"
          "${local.oidc_url}:sub" = "${var.github_oidc_sub_prefix}:ref:refs/heads/main"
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

# --- For the GitHub repository's Actions variables ---

output "AWS_ROLE_ARN" {
  value = aws_iam_role.github_images.arn
}

output "AWS_REGION" {
  value = var.region
}

output "ECR_REPOSITORY_PREFIX" {
  value = var.name
}
