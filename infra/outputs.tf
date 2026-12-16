output "region" {
  value = var.region
}

output "release" {
  description = "The deployed release; the deploy workflow keeps it when no other is given."
  value       = var.release
}

output "api_url" {
  description = "The API, through the load balancer."
  value       = "http://${aws_lb.api.dns_name}"
}

output "files_bucket" {
  description = "Upload input files here; bad-transactions files are written under bad-transactions/."
  value       = aws_s3_bucket.files.bucket
}

output "kafka_bootstrap" {
  description = "The broker, inside the VPC."
  value       = local.kafka_bootstrap
}

output "kafka_instance_id" {
  description = "For a shell on the Kafka host: aws ssm start-session --target <this>."
  value       = aws_instance.kafka.id
}

output "ecs_cluster" {
  value = aws_ecs_cluster.this.name
}

output "prometheus_endpoint" {
  value = aws_prometheus_workspace.this.prometheus_endpoint
}

output "grafana_url" {
  description = "Grafana, through the load balancer (allowed_cidrs only)."
  value       = "http://${aws_lb.api.dns_name}/grafana/"
}

output "grafana_admin_password_parameter" {
  description = "aws ssm get-parameter --with-decryption --name <this> --query Parameter.Value --output text"
  value       = aws_ssm_parameter.grafana_admin_password.name
}
