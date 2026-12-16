# Kafka: one KRaft broker on a small EC2 instance (MSK isn't available on the AWS free plan). The same image and
# settings as docker-compose.yml; topics live on a separate EBS volume, so replacing the instance (a new AMI or
# changed settings) keeps them. Reachable only from the worker and the collector, inside the VPC, plaintext (PoC).
#
# Shell access without SSH keys: `aws ssm start-session --target <kafka_instance_id output>`.

data "aws_ssm_parameter" "al2023_arm64" {
  name = "/aws/service/ami-amazon-linux-latest/al2023-ami-kernel-default-arm64"
}

locals {
  # A fixed address, advertised to clients, so it survives instance replacement.
  kafka_private_ip = cidrhost(aws_subnet.public[0].cidr_block, 10)
  kafka_bootstrap  = "${local.kafka_private_ip}:9092"
}

resource "aws_iam_role" "kafka" {
  name = "${local.name}-kafka"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Service = "ec2.amazonaws.com" }
      Action    = "sts:AssumeRole"
    }]
  })
}

# Session Manager instead of SSH.
resource "aws_iam_role_policy_attachment" "kafka_ssm" {
  role       = aws_iam_role.kafka.name
  policy_arn = "arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore"
}

resource "aws_iam_role_policy" "kafka_logs" {
  name = "broker-logs"
  role = aws_iam_role.kafka.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect   = "Allow"
      Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
      Resource = "${aws_cloudwatch_log_group.service["kafka"].arn}:*"
    }]
  })
}

resource "aws_iam_instance_profile" "kafka" {
  name = "${local.name}-kafka"
  role = aws_iam_role.kafka.name
}

resource "aws_ebs_volume" "kafka" {
  availability_zone = aws_subnet.public[0].availability_zone
  size              = 20
  type              = "gp3"
  encrypted         = true

  tags = { Name = "${local.name}-kafka-data" }
}

resource "aws_instance" "kafka" {
  ami                  = data.aws_ssm_parameter.al2023_arm64.value
  instance_type        = "t4g.small"
  subnet_id            = aws_subnet.public[0].id
  private_ip           = local.kafka_private_ip
  iam_instance_profile = aws_iam_instance_profile.kafka.name
  # For pulling the image and reaching AWS APIs (no NAT gateway); the security group accepts nothing from outside.
  associate_public_ip_address = true
  vpc_security_group_ids      = [aws_security_group.kafka.id]

  user_data = templatefile("${path.module}/kafka-user-data.sh.tftpl", {
    volume_id  = replace(aws_ebs_volume.kafka.id, "-", "")
    private_ip = local.kafka_private_ip
    region     = var.region
    log_group  = aws_cloudwatch_log_group.service["kafka"].name
    image      = "apache/kafka:4.1.0"
  })
  # Changed settings take effect on a new instance; the data volume moves over to it.
  user_data_replace_on_change = true

  metadata_options {
    http_tokens = "required"
  }

  root_block_device {
    volume_size = 8
    volume_type = "gp3"
    encrypted   = true
  }

  tags = { Name = "${local.name}-kafka" }

  lifecycle {
    # A newer Amazon Linux image alone doesn't replace the broker.
    ignore_changes = [ami]
  }
}

resource "aws_volume_attachment" "kafka" {
  device_name = "/dev/sdf"
  volume_id   = aws_ebs_volume.kafka.id
  instance_id = aws_instance.kafka.id
  # Unmounted cleanly before the volume moves to a replacement instance.
  stop_instance_before_detaching = true
}

# Recovers the instance onto healthy hardware if AWS's own checks fail, and tells the alert email.
resource "aws_cloudwatch_metric_alarm" "kafka_recover" {
  alarm_name          = "${local.name}-kafka-recover"
  alarm_description   = "The Kafka host failed its system status check; EC2 recovers it onto healthy hardware"
  namespace           = "AWS/EC2"
  metric_name         = "StatusCheckFailed_System"
  dimensions          = { InstanceId = aws_instance.kafka.id }
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 2
  comparison_operator = "GreaterThanThreshold"
  threshold           = 0
  alarm_actions       = ["arn:aws:automate:${var.region}:ec2:recover", aws_sns_topic.alerts.arn]
}
