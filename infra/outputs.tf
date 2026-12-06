output "region" {
  value = var.region
}

output "api_url" {
  description = "The API, through the load balancer."
  value       = "http://${aws_lb.api.dns_name}"
}

output "ecr_repositories" {
  value = local.ecr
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

output "grafana_workspace_id" {
  value = var.enable_managed_grafana ? aws_grafana_workspace.this[0].id : null
}

output "grafana_setup_service_account_id" {
  value = var.enable_managed_grafana ? aws_grafana_workspace_service_account.setup[0].service_account_id : null
}
