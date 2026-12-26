#!/usr/bin/env bash
# Fails if a configuration file gives a secret property a value: in config-repo/ and the services' application*.yml,
# every property whose name says it's a secret (password, secret, credentials, keys, tokens) must be a placeholder,
# ${ENV} or ${ENV:} (filled in from a Docker Compose secret, or SSM on AWS), never the secret itself.
#
# Usage: check-secret-properties.sh [repository root]   (default: the current directory)
# Needs jq and yq (both on GitHub's Ubuntu runners).
set -euo pipefail

root=${1:-.}
# The last part of the property name, e.g. password, client-secret, secret-access-key, access-key-id, api-token.
secret_name='(^|-)(password|passwd|secret|credentials?|private-key|access-key|access-key-id|api-key|token)$|(^|-)secret-'
# ${NAME} or ${NAME:} with no default value.
placeholder='^\$\{[A-Za-z0-9_.-]+:?\}$'
failures=0

while IFS= read -r file; do
	while IFS=$'\t' read -r property value; do
		last=${property##*.}
		shopt -s nocasematch
		if [[ $last =~ $secret_name ]] && [[ -n $value ]] && ! [[ $value =~ $placeholder ]]; then
			echo "::error file=${file#"$root"/}::$property has a value; use a placeholder like \${ENV} and keep the secret in secrets/ (local) or SSM (AWS)."
			failures=$((failures + 1))
		fi
		shopt -u nocasematch
	done < <(yq -o=json '.' "$file" < /dev/null |
		jq -r 'paths(scalars) as $p | [($p | map(tostring) | join(".")), (getpath($p) | tostring)] | @tsv')
done < <(find "$root/config-repo" "$root"/*/src/main/resources -maxdepth 1 \( -name '*.yml' -o -name '*.yaml' \) 2>/dev/null | sort)

if [ "$failures" -gt 0 ]; then
	echo "$failures secret propert$([ "$failures" = 1 ] && echo y || echo ies) with a value." >&2
	exit 1
fi
echo "No secret values in the configuration."
