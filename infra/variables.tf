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
  description = "Who may call the API through the load balancer, e.g. [\"203.0.113.7/32\"] for your own IP. The API has no authentication and the listener is plain HTTP, so keep this narrow."
  type        = list(string)
  # Kept out of plan output, which is public in a public repository's workflow runs.
  sensitive = true
}

variable "alert_email" {
  description = "Receives alerts (via SNS; confirm the subscription email) and budget warnings."
  type        = string
  sensitive   = true
}

# Each service is built only when it changes, so each has its own tag: the commit SHA it was built from.
variable "api_image_tag" {
  description = "Tag of the API image in ECR."
  type        = string
}

variable "worker_image_tag" {
  description = "Tag of the ingestion worker image in ECR."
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

variable "kafka_version" {
  description = "MSK Kafka version; `aws kafka list-kafka-versions` lists what the region offers."
  type        = string
  default     = "3.9.x"
}

variable "db_password_version" {
  description = "Increase to generate and apply a new database password (then redeploy the services)."
  type        = number
  default     = 1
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

variable "enable_managed_grafana" {
  description = "Create an Amazon Managed Grafana workspace. Needs IAM Identity Center enabled in the account first."
  type        = bool
  default     = true
}

variable "grafana_version" {
  type    = string
  default = "10.4"
}

variable "grafana_admin_user_ids" {
  description = "IAM Identity Center user ids made Grafana admins."
  type        = list(string)
  default     = []
}
