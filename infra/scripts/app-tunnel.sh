#!/usr/bin/env bash
# Reaches the deployed app from any network, without an allowed IP (allowed_cidrs): forwards localhost:<port> to the
# load balancer's private address in the VPC, through the Kafka host (SSM port forwarding, signed in with your AWS
# credentials; nothing is opened to the internet). The browser keeps using the app's own name, pointed at this
# machine by /etc/hosts, so the certificate, Keycloak's redirects and Grafana work as usual.
#
# Usage (the app_tunnel_command output fills these in): app-tunnel.sh <region> <kafka instance id> <load balancer name>
#   <host name> <port>
# Needs the AWS CLI with the Session Manager plugin, and permission for ssm:StartSession and
# ec2:DescribeNetworkInterfaces. Stops with Ctrl-C, or after SSM's idle timeout (20 minutes by default); run it again.
set -euo pipefail

region=$1
instance=$2
load_balancer=$3
host=$4
port=$5

# The private address of one of the load balancer's nodes. Its public addresses wouldn't do: from the Kafka host,
# that traffic leaves the VPC and arrives from the host's public IP, which isn't allowed.
address=$(aws ec2 describe-network-interfaces --region "$region" \
	--filters "Name=description,Values=ELB app/$load_balancer/*" \
	--query 'NetworkInterfaces[0].PrivateIpAddress' --output text)
if [ -z "$address" ] || [ "$address" = None ]; then
	echo "No network interface found for load balancer $load_balancer in $region." >&2
	exit 1
fi

if ! grep -Eq "^[[:space:]]*127\.0\.0\.1[[:space:]]+([^#]*[[:space:]])?${host//./\\.}([[:space:]]|$)" /etc/hosts; then
	echo "Add this line to /etc/hosts, so $host points at the tunnel (e.g. sudo sh -c 'echo \"127.0.0.1 $host\" >> /etc/hosts'):"
	echo "  127.0.0.1 $host"
	echo
fi
scheme=https
[ "$port" = 443 ] || scheme=http
echo "Open $scheme://$host once the session has started. Ctrl-C ends it. Remove the /etc/hosts line afterwards:"
echo "while it's there, $host only works through this tunnel."
echo

exec aws ssm start-session --region "$region" --target "$instance" \
	--document-name AWS-StartPortForwardingSessionToRemoteHost \
	--parameters "host=$address,portNumber=$port,localPortNumber=$port"
