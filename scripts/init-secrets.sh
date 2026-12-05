#!/bin/sh
# Creates the git-ignored secrets/ folder that docker-compose.yml reads, with a random value for each secret listed in
# secrets.example/. Existing secret files are left alone, so it's safe to run again (e.g. after a secret is added).
set -eu
cd "$(dirname "$0")/.."
mkdir -p secrets
chmod 700 secrets
for example in secrets.example/*; do
	name=$(basename "$example")
	[ "$name" = "README.md" ] && continue
	if [ -e "secrets/$name" ]; then
		echo "kept     secrets/$name"
	else
		# 32 random characters from [A-Za-z0-9], safe in URLs, SQL and shells.
		LC_ALL=C tr -dc 'A-Za-z0-9' < /dev/urandom | head -c 32 > "secrets/$name"
		chmod 600 "secrets/$name"
		echo "created  secrets/$name"
	fi
done
