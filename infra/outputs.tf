output "region" {
  value = var.region
}

# The deployed images; the terraform workflow keeps them when no other tag is given.
output "api_image_tag" {
  value = var.api_image_tag
}

output "worker_image_tag" {
  value = var.worker_image_tag
}

output "api_url" {
  description = "The API, through the load balancer."
  value       = "http://${aws_lb.api.dns_name}"
}

output "files_bucket" {
  description = "Upload input files here; bad-transactions files are written under bad-transactions/."
  value       = aws_s3_bucket.files.bucket
}

output "msk_bootstrap_brokers_tls" {
  value = aws_msk_cluster.this.bootstrap_brokers_tls
}

output "ecs_cluster" {
  value = aws_ecs_cluster.this.name
}

output "prometheus_endpoint" {
  value = aws_prometheus_workspace.this.prometheus_endpoint
}

output "grafana_url" {
  value = var.enable_managed_grafana ? "https://${aws_grafana_workspace.this[0].endpoint}" : null
}

output "grafana_token" {
  description = "For grafana/; read from this state, never shown."
  value       = var.enable_managed_grafana ? aws_grafana_workspace_service_account_token.terraform[0].key : null
  sensitive   = true
}
