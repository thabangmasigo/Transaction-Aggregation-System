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

output "app_tunnel_command" {
  description = <<-EOT
    The app without an allowed IP (allowed_cidrs): forwards localhost:443 (80 without a domain) to the load balancer's
    private address through the Kafka host (SSM, needs the Session Manager plugin), so it works from any network with
    your AWS credentials. Run it from the repository root; it says which /etc/hosts line to add while it runs (remove
    it afterwards). Then open the url output.
  EOT
  value       = "infra/scripts/app-tunnel.sh ${var.region} ${aws_instance.kafka.id} ${aws_lb.api.name} ${local.app_host} ${local.https ? 443 : 80}"
}

output "db_tunnel_command" {
  description = <<-EOT
    The database isn't reachable from outside the VPC. This forwards localhost:15432 to it through the Kafka host (SSM,
    no open ports; needs the Session Manager plugin). Then connect to localhost:15432, database transactions, SSL
    required: as the master user transactions (db_password_parameter), or as a service's user (db_password_parameters).
    The services' tables are in schemas named like their users (db_users).
  EOT
  value       = "aws ssm start-session --region ${var.region} --target ${aws_instance.kafka.id} --document-name AWS-StartPortForwardingSessionToRemoteHost --parameters host=${aws_db_instance.this.address},portNumber=5432,localPortNumber=15432"
}

output "db_password_parameter" {
  description = "The master user's (transactions): aws ssm get-parameter --name <this> --with-decryption --query Parameter.Value --output text"
  value       = aws_ssm_parameter.db_password.name
}

output "db_users" {
  description = "Each service's database user, which owns only the schema of the same name."
  value       = { for user, service in local.db_users : service => user }
}

output "db_password_parameters" {
  description = "Each database user's password: aws ssm get-parameter --name <one> --with-decryption --query Parameter.Value --output text"
  value       = { for user, parameter in aws_ssm_parameter.db_user_password : user => parameter.name }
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

output "db_endpoint" {
  description = "The database's host:port, as in config-repo/application-aws.yml (spring.datasource.url)."
  value       = aws_db_instance.this.endpoint
}

output "config_repo_values" {
  description = "What config-repo/ must say for this stack, per file and property; after an apply, the deploy workflow warns where it differs (e.g. after a rebuild)."
  value = {
    "application-aws.yml" = {
      "spring.datasource.url" = "jdbc:postgresql://${aws_db_instance.this.endpoint}/${local.db_name}"
    }
    "transaction-aggregation-api-aws.yml" = {
      "spring.datasource.username" = "aggregation"
    }
    "transaction-aggregator-ingestion-worker-aws.yml" = {
      "spring.datasource.username"                            = "file_ingestion"
      "spring.kafka.bootstrap-servers"                        = local.kafka_bootstrap
      "spring.security.oauth2.resourceserver.jwt.issuer-uri"  = local.keycloak_public_realm
      "spring.security.oauth2.resourceserver.jwt.jwk-set-uri" = "${local.keycloak_internal_realm}/protocol/openid-connect/certs"
      "transaction-aggregator.aggregation-api.base-url"       = "http://${local.api_dns}:8080"
      "transaction-aggregator.files.s3.region"                = var.region
      "transaction-aggregator.files.bad-files.bucket"         = aws_s3_bucket.files.bucket
      "transaction-aggregator.files.uploads.bucket"           = aws_s3_bucket.files.bucket
    }
    "transaction-aggregation-gateway-aws.yml" = {
      "spring.datasource.username"           = "gateway"
      "server.servlet.session.cookie.secure" = tostring(local.https)
      "gateway.urls.keycloak-public"         = local.keycloak_public_realm
      "gateway.urls.keycloak-internal"       = local.keycloak_internal_realm
      "gateway.urls.worker"                  = "http://${local.worker_dns}:8081"
      "gateway.urls.api"                     = "http://${local.api_dns}:8080"
    }
  }
}
