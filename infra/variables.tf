variable "region" {
  description = "AWS region. us-east-1 and eu-west-1 are among the cheapest; af-south-1 costs roughly 20-30% more."
  type        = string
  default     = "us-east-1"
}

variable "name" {
  description = "Prefix for resource names."
  type        = string
  default     = "transaction-aggregation"
}

variable "allowed_cidrs" {
  description = "Who may reach the load balancer, e.g. [\"203.0.113.7/32\"] for your own IP. Keep this narrow: it's a demo. Can be [] (no public access): the app_tunnel_command output reaches it from anywhere, with AWS credentials."
  type        = list(string)
  # Kept out of plan output, which is public in a public repository's workflow runs.
  sensitive = true
}

variable "domain_name" {
  description = "The demo's domain, e.g. demo.example.com, for HTTPS. Its certificate is requested in the bootstrap (same domain_name there) and must be issued first. Empty: plain HTTP on the load balancer's own name."
  type        = string
  default     = ""
}

variable "alert_email" {
  description = "Receives alerts (via SNS; confirm the subscription email) and budget warnings."
  type        = string
  sensitive   = true
}

variable "release" {
  description = "Release to deploy: the tag both services' images carry in ECR (images workflow), e.g. v0.1.3."
  type        = string
}

variable "api_min_tasks" {
  type    = number
  default = 1
}

variable "api_max_tasks" {
  type    = number
  default = 4
}

variable "gateway_min_tasks" {
  type    = number
  default = 1
}

variable "gateway_max_tasks" {
  type    = number
  default = 3
}

variable "worker_min_tasks" {
  type    = number
  default = 1
}

variable "worker_max_tasks" {
  description = "More workers than transaction-events partitions (6) would sit idle."
  type        = number
  default     = 6
}

variable "worker_scale_out_lag" {
  description = "Scale the worker out while its consumer lag on transaction-events is above this many events."
  type        = number
  default     = 10000
}

variable "secret_versions" {
  description = <<-EOT
    One version per generated secret (SSM parameter). Increase one and apply to generate a new value and store it in
    SSM; see "Rotating secrets" in the README for what else each one needs. Override the whole map: list them all.
  EOT
  type        = map(number)
  default = {
    # The master database user's; 2 realigned the database with the parameter after they were created with different
    # passwords.
    "db-password" = 2
    # Each service's database user (postgres/setup/).
    "db-aggregation-password"    = 1
    "db-file-ingestion-password" = 1
    "db-gateway-password"        = 1
    "db-keycloak-password"       = 1
    # Keycloak and Grafana read these only when they first start; change them in the app too.
    "keycloak-admin-password" = 1
    "gateway-client-secret"   = 1
    "demo-user-password"      = 1
    "demo-admin-password"     = 1
    "grafana-admin-password"  = 1
  }

  validation {
    condition = alltrue([for name in [
      "db-password", "db-aggregation-password", "db-file-ingestion-password", "db-gateway-password",
      "db-keycloak-password", "keycloak-admin-password", "gateway-client-secret", "demo-user-password",
      "demo-admin-password", "grafana-admin-password",
    ] : contains(keys(var.secret_versions), name)])
    error_message = "secret_versions must list every secret (see the default)."
  }
}

variable "force_destroy_bucket" {
  description = "Let `terraform destroy` delete the files bucket even when it holds files."
  type        = bool
  default     = false
}

variable "monthly_budget_usd" {
  description = "AWS Budget: emails at 50%, 80% and 100% of this, and when the forecast exceeds it."
  type        = number
  default     = 100
}
