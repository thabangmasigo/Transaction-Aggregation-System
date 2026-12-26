#!/usr/bin/env bash
# Runs the db-setup task once and waits for it (terraform_data.db_setup in db-setup.tf runs this during the apply).
# Fails, so the apply stops before the services are deployed, if the task doesn't finish with exit code 0; prints
# its log either way.
#
# Environment: AWS_REGION, CLUSTER, TASK_DEFINITION, SUBNETS (comma-separated), SECURITY_GROUP, LOG_GROUP.
set -euo pipefail

task=$(aws ecs run-task --region "$AWS_REGION" --cluster "$CLUSTER" --task-definition "$TASK_DEFINITION" \
	--launch-type FARGATE \
	--network-configuration "awsvpcConfiguration={subnets=[$SUBNETS],securityGroups=[$SECURITY_GROUP],assignPublicIp=ENABLED}" \
	--query 'tasks[0].taskArn' --output text)
echo "db-setup: started $task"

# The waiter gives up after 10 minutes; the task takes about one.
aws ecs wait tasks-stopped --region "$AWS_REGION" --cluster "$CLUSTER" --tasks "$task"

exit_code=$(aws ecs describe-tasks --region "$AWS_REGION" --cluster "$CLUSTER" --tasks "$task" \
	--query "tasks[0].containers[?name=='setup'].exitCode | [0]" --output text)

echo "db-setup: log"
aws logs get-log-events --region "$AWS_REGION" --log-group-name "$LOG_GROUP" \
	--log-stream-name "db-setup/setup/${task##*/}" --start-from-head --query 'events[].message' --output text \
	2>/dev/null | tr '\t' '\n' || echo "(no log)"

if [ "$exit_code" != "0" ]; then
	reason=$(aws ecs describe-tasks --region "$AWS_REGION" --cluster "$CLUSTER" --tasks "$task" \
		--query 'tasks[0].stoppedReason' --output text)
	echo "db-setup: failed (exit code $exit_code; $reason)" >&2
	exit 1
fi
echo "db-setup: done"
