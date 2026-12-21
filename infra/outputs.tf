output "region" {
  value = var.region
}

output "release" {
  description = "The deployed release; the deploy workflow keeps it when no other is given."
  value       = var.release
}

output "url" {
  description = "The demo: sign in as demo or admin (passwords: keycloak_secret_parameters)."
  value       = local.public_url
}

output "dns_record" {
  description = "With a domain: the record to add at your DNS provider, pointing it at the load balancer."
  value       = local.https ? "${var.domain_name} CNAME ${aws_lb.api.dns_name}" : null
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
  value       = "${local.public_url}/grafana/"
}

output "grafana_admin_password_parameter" {
  description = "aws ssm get-parameter --with-decryption --name <this> --query Parameter.Value --output text"
  value       = aws_ssm_parameter.grafana_admin_password.name
}

output "keycloak_secret_parameters" {
  description = "SSM parameters with the demo users' and Keycloak admin's passwords: aws ssm get-parameter --with-decryption --name <one> --query Parameter.Value --output text"
  value       = { for name, parameter in aws_ssm_parameter.keycloak : name => parameter.name if name != "gateway-client-secret" }
}
