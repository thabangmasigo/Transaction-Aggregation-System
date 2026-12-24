#!/usr/bin/env bash
# Compares config-repo/ with what the Terraform stack says it must hold (the config_repo_values output, as JSON) and
# warns, per property, where they differ: e.g. after the stack was rebuilt with a new database or bucket. Warns only
# (exit 0), so a deploy isn't stopped by it; the services use what config-repo/ says.
#
# Usage: check-config-repo.sh <config_repo_values.json> <config-repo directory>
# Needs jq and yq (both on GitHub's Ubuntu runners).
set -euo pipefail

expected=$1
dir=$2
mismatches=0

while read -r file; do
  path="$dir/$file"
  if [ ! -f "$path" ]; then
    echo "::warning file=config-repo/$file::Missing; the stack expects it."
    mismatches=$((mismatches + 1))
    continue
  fi
  # The file's settings as "dotted.key<TAB>value" lines.
  actual=$(yq -o=json '.' "$path" < /dev/null | jq -r 'paths(scalars) as $p | "\($p | map(tostring) | join("."))\t\(getpath($p))"')
  while IFS=$'\t' read -r key value; do
    found=$(printf '%s\n' "$actual" | awk -F'\t' -v key="$key" '$1 == key { print $2; found = 1 } END { exit !found }') \
      || found="<missing>"
    if [ "$found" != "$value" ]; then
      echo "::warning file=config-repo/$file::$key is $found, but the stack says $value. Update config-repo/ and restart the service."
      mismatches=$((mismatches + 1))
    fi
  done < <(jq -r --arg file "$file" '.[$file] | to_entries[] | "\(.key)\t\(.value)"' "$expected")
done < <(jq -r 'keys[]' "$expected")

if [ "$mismatches" -eq 0 ]; then
  echo "config-repo/ matches the stack."
else
  echo "config-repo/ differs from the stack in $mismatches place(s)."
fi
