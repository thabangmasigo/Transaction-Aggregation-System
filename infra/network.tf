# One VPC over two AZs. Public subnets hold the load balancer, the ECS tasks and the Kafka host; private subnets hold
# RDS, which has no route to the internet.
#
# PoC cost trade-off: tasks get public IPs instead of sitting behind a NAT gateway (~$33/month each, plus data).
# Their security groups accept nothing from the internet. Production would use private subnets with NAT or VPC
# endpoints.

resource "aws_vpc" "this" {
  cidr_block           = "10.20.0.0/16"
  enable_dns_support   = true
  enable_dns_hostnames = true

  tags = { Name = local.name }
}

resource "aws_internet_gateway" "this" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = local.name }
}

resource "aws_subnet" "public" {
  count                   = length(local.azs)
  vpc_id                  = aws_vpc.this.id
  availability_zone       = local.azs[count.index]
  cidr_block              = cidrsubnet(aws_vpc.this.cidr_block, 8, count.index)
  map_public_ip_on_launch = false

  tags = { Name = "${local.name}-public-${local.azs[count.index]}" }
}

resource "aws_subnet" "private" {
  count             = length(local.azs)
  vpc_id            = aws_vpc.this.id
  availability_zone = local.azs[count.index]
  cidr_block        = cidrsubnet(aws_vpc.this.cidr_block, 8, 100 + count.index)

  tags = { Name = "${local.name}-private-${local.azs[count.index]}" }
}

resource "aws_route_table" "public" {
  vpc_id = aws_vpc.this.id

  route {
    cidr_block = "0.0.0.0/0"
    gateway_id = aws_internet_gateway.this.id
  }

  tags = { Name = "${local.name}-public" }
}

resource "aws_route_table_association" "public" {
  count          = length(aws_subnet.public)
  subnet_id      = aws_subnet.public[count.index].id
  route_table_id = aws_route_table.public.id
}

resource "aws_route_table" "private" {
  vpc_id = aws_vpc.this.id
  tags   = { Name = "${local.name}-private" }
}

resource "aws_route_table_association" "private" {
  count          = length(aws_subnet.private)
  subnet_id      = aws_subnet.private[count.index].id
  route_table_id = aws_route_table.private.id
}

# S3 traffic stays on the AWS network. Gateway endpoints are free.
resource "aws_vpc_endpoint" "s3" {
  vpc_id            = aws_vpc.this.id
  service_name      = "com.amazonaws.${var.region}.s3"
  vpc_endpoint_type = "Gateway"
  route_table_ids   = [aws_route_table.public.id, aws_route_table.private.id]

  tags = { Name = "${local.name}-s3" }
}

# --- Security groups: each allows only what the services need from each other ---

resource "aws_security_group" "alb" {
  name        = "${local.name}-alb"
  description = "Load balancer: HTTP from the allowed CIDRs"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "api" {
  name        = "${local.name}-api"
  description = "API tasks"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "worker" {
  name        = "${local.name}-worker"
  description = "Ingestion worker tasks"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "collector" {
  name        = "${local.name}-collector"
  description = "Metrics collector (ADOT, kafka-exporter, blackbox-exporter)"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "db" {
  name        = "${local.name}-db"
  description = "RDS Postgres"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "kafka" {
  name        = "${local.name}-kafka"
  description = "Kafka host"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "gateway" {
  name        = "${local.name}-gateway"
  description = "Gateway tasks (UI, login, API proxy)"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "keycloak" {
  name        = "${local.name}-keycloak"
  description = "Keycloak tasks (users and login)"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "db_setup" {
  name        = "${local.name}-db-setup"
  description = "db-setup task (database users and schemas)"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "config_server" {
  name        = "${local.name}-config-server"
  description = "Config server task (deployment settings from config-repo/)"
  vpc_id      = aws_vpc.this.id
}

resource "aws_security_group" "grafana" {
  name        = "${local.name}-grafana"
  description = "Grafana task"
  vpc_id      = aws_vpc.this.id
}

resource "aws_vpc_security_group_ingress_rule" "alb_http" {
  # By position: the CIDRs are sensitive, so they can't be for_each keys. Only how many there are is shown.
  count             = nonsensitive(length(var.allowed_cidrs))
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = var.allowed_cidrs[count.index]
  from_port         = 80
  to_port           = 80
  ip_protocol       = "tcp"
  description       = "HTTP from an allowed CIDR (redirected to HTTPS with a domain)"
}

resource "aws_vpc_security_group_ingress_rule" "alb_https" {
  count             = local.https ? nonsensitive(length(var.allowed_cidrs)) : 0
  security_group_id = aws_security_group.alb.id
  cidr_ipv4         = var.allowed_cidrs[count.index]
  from_port         = 443
  to_port           = 443
  ip_protocol       = "tcp"
  description       = "HTTPS from an allowed CIDR"
}

locals {
  # [security group, port, source security group, description]
  service_ingress = {
    api_from_gateway      = [aws_security_group.api.id, 8080, aws_security_group.gateway.id, "Aggregation queries from the gateway"]
    api_from_worker       = [aws_security_group.api.id, 8080, aws_security_group.worker.id, "Batches from the worker"]
    api_mgmt_from_coll    = [aws_security_group.api.id, 8090, aws_security_group.collector.id, "Metrics and health"]
    worker_from_collector = [aws_security_group.worker.id, 8081, aws_security_group.collector.id, "Metrics and health"]
    worker_from_gateway   = [aws_security_group.worker.id, 8081, aws_security_group.gateway.id, "File API from the gateway"]
    gateway_from_alb      = [aws_security_group.gateway.id, 8000, aws_security_group.alb.id, "UI and APIs from the load balancer"]
    gateway_health_alb    = [aws_security_group.gateway.id, 8001, aws_security_group.alb.id, "Health checks"]
    db_from_gateway       = [aws_security_group.db.id, 5432, aws_security_group.gateway.id, "Postgres (sessions) from the gateway"]
    keycloak_from_alb     = [aws_security_group.keycloak.id, 8080, aws_security_group.alb.id, "Login pages from the load balancer"]
    keycloak_health_alb   = [aws_security_group.keycloak.id, 9000, aws_security_group.alb.id, "Health checks"]
    keycloak_from_gateway = [aws_security_group.keycloak.id, 8080, aws_security_group.gateway.id, "Tokens and keys, for the gateway"]
    keycloak_from_worker  = [aws_security_group.keycloak.id, 8080, aws_security_group.worker.id, "Signing keys, for the worker"]
    db_from_keycloak      = [aws_security_group.db.id, 5432, aws_security_group.keycloak.id, "Postgres from Keycloak"]
    db_from_api           = [aws_security_group.db.id, 5432, aws_security_group.api.id, "Postgres from the API"]
    db_from_worker        = [aws_security_group.db.id, 5432, aws_security_group.worker.id, "Postgres from the worker"]
    db_from_db_setup      = [aws_security_group.db.id, 5432, aws_security_group.db_setup.id, "Postgres from db-setup (users and schemas)"]
    # For looking at the data: an SSM port-forwarding session through the Kafka host (the db_tunnel_command output).
    db_from_kafka        = [aws_security_group.db.id, 5432, aws_security_group.kafka.id, "Postgres via SSM port forwarding on the Kafka host"]
    kafka_from_worker    = [aws_security_group.kafka.id, 9092, aws_security_group.worker.id, "Kafka from the worker"]
    kafka_from_collector = [aws_security_group.kafka.id, 9092, aws_security_group.collector.id, "Kafka from kafka-exporter"]
    grafana_from_alb     = [aws_security_group.grafana.id, 3000, aws_security_group.alb.id, "Grafana from the load balancer"]
    # A way in without an allowed IP: an SSM port-forwarding session through the Kafka host to the load balancer's
    # private address (the app_tunnel_command output).
    alb_from_kafka = [aws_security_group.alb.id, local.https ? 443 : 80, aws_security_group.kafka.id, "The app via SSM port forwarding on the Kafka host"]
    # The services read their deployment settings at startup.
    config_from_api     = [aws_security_group.config_server.id, 8888, aws_security_group.api.id, "Settings for the API"]
    config_from_worker  = [aws_security_group.config_server.id, 8888, aws_security_group.worker.id, "Settings for the worker"]
    config_from_gateway = [aws_security_group.config_server.id, 8888, aws_security_group.gateway.id, "Settings for the gateway"]
  }
}

resource "aws_vpc_security_group_ingress_rule" "service" {
  for_each                     = local.service_ingress
  security_group_id            = each.value[0]
  from_port                    = each.value[1]
  to_port                      = each.value[1]
  ip_protocol                  = "tcp"
  referenced_security_group_id = each.value[2]
  description                  = each.value[3]
}

# Outbound: the load balancer, the tasks and the Kafka host (images, CloudWatch, S3, SSM, AMP, each other). RDS only
# answers.
resource "aws_vpc_security_group_egress_rule" "all" {
  for_each = {
    alb       = aws_security_group.alb.id
    api       = aws_security_group.api.id
    worker    = aws_security_group.worker.id
    collector = aws_security_group.collector.id
    grafana   = aws_security_group.grafana.id
    kafka     = aws_security_group.kafka.id
    # Fetches config-repo/ from GitHub.
    config_server = aws_security_group.config_server.id
    gateway       = aws_security_group.gateway.id
    keycloak      = aws_security_group.keycloak.id
    # Images, SSM and the setup script in S3.
    db_setup = aws_security_group.db_setup.id
  }
  security_group_id = each.value
  cidr_ipv4         = "0.0.0.0/0"
  ip_protocol       = "-1"
  description       = "All outbound"
}
