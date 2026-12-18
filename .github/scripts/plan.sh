#!/usr/bin/env bash
# Plans a CI run of the checked-out HEAD and prints the plan as `key=value` lines. Needs the full history of the
# checkout. docs/ci.md describes the tiers and the docs-only rule.
#
# Environment:
#   EVENT_NAME  the GitHub event: pull_request, merge_group, push, schedule, or workflow_dispatch.
#   BASE_REF    for merge_group: the full ref of the branch the merge group will be merged into.
#   BASE_SHA    for push: the previous head of the branch.
#   FORCED      "true" for a force push.
set -euo pipefail

# Both tiers split the slowest test jobs into shards that run side by side. shardTests in
# build-logic/src/main/kotlin/testShards.kt assigns the tests to the shards.
pr_daemon_shards=2
pr_integration_shards=7
full_integration_shards=4

# Prints the changed paths between $1 and HEAD (renames as both paths), or fails when $1 is missing or unknown.
changed_files() {
  local base="$1"
  if [ -z "$base" ] || ! git cat-file -e "$base^{commit}" 2>/dev/null; then
    return 1
  fi
  git diff --no-renames --name-only "$base" HEAD
}

# Prints "true" when every changed path in $1 is documentation that no build task, test, or generated-page check reads,
# or configuration that only the prek hooks read: files under docs/, Markdown files in the repository root, the coding
# agent files under .agents/ and .claude/, and the lint configuration files and hook scripts in lint_config. The bundled
# mops skill under skills/ is not one of them: a Gradle check compares its references with the generated pages.
# docs/reference/ is left out for the generated command reference pages proposed in PR #175, which a Gradle check
# compares with the CLI. Prints "false" when nothing changed.
is_docs_only() {
  local changed="$1"
  local lint_config='\.markdownlint-cli2\.yaml|\.pre-commit-config\.yaml|\.prettierrc\.yaml|\.prettierignore|\.editorconfig|tools/(markdownlint|pre-commit)/.+'
  if [ -n "$changed" ] && ! grep -qvE "^(docs/.+|[^/]+\.md|\.agents/.+|\.claude/.+|$lint_config)$" <<< "$changed" && ! grep -qE '^docs/reference/' <<< "$changed"; then
    echo true
  else
    echo false
  fi
}

# Prints "true" when any changed path in $1 can alter the Gradle wrapper, dependencies, build logic, or cached MPS
# distributions.
is_deps_changed() {
  local changed="$1"
  if [ -n "$changed" ] && grep -qE '^(gradle\.properties|settings\.gradle\.kts|(.+/)?build\.gradle\.kts|gradle/.+|build-logic/.+|\.github/actions/mps-distributions/.+)$' <<< "$changed"; then
    echo true
  else
    echo false
  fi
}

# Prints the matrix entries for the MPS versions in the JSON array $1, each split into $2 shards.
shards() {
  jq -c --argjson count "$2" '[.[] as $mps | range(1; $count + 1) | {mps: $mps, shard: ., shards: $count}]' <<< "$1"
}

tree="$(git rev-parse 'HEAD^{tree}')"
versions="$(sed -n 's/^supportedMpsVersions=//p' gradle.properties | jq -Rc 'split(",") | map(gsub("^\\s+|\\s+$"; ""))')"
releases="$(jq -c 'map(select(. != "Prerelease")) | sort_by(split(".") | map(tonumber))' <<< "$versions")"
marker_key=''
docs_only=false
deps_changed=false
allow_merge_group_skip=false
case "$EVENT_NAME" in
  pull_request)
    tier='pr'
    marker_key="ci-passed-pr-$tree"
    newest="$(jq -c '[last]' <<< "$releases")"
    # The oldest release runs in one job and the newest in shards. A single release runs in shards only.
    oldest="$(jq -c 'if length > 1 then [first] else [] end' <<< "$releases")"
    daemon_jobs="$(jq -c -s add <<< "$(shards "$oldest" 1) $(shards "$newest" "$pr_daemon_shards")")"
    integration_jobs="$(shards "$newest" "$pr_integration_shards")"
    # HEAD is the merge commit of the pull request and HEAD^1 is the base branch.
    if changed="$(changed_files "$(git rev-parse 'HEAD^1')")"; then
      docs_only="$(is_docs_only "$changed")"
    fi
    ;;
  merge_group)
    tier='full'
    daemon_jobs="$(shards "$versions" 1)"
    integration_jobs="$(shards "$versions" "$full_integration_shards")"
    # Compare with the target branch, not with the group's parent commit: the parent can be the commit of an earlier
    # group in the queue, whose changes are not on the target branch yet. No marker is saved, because pull request runs
    # cannot read caches saved on merge queue refs.
    base="$(git merge-base "refs/remotes/origin/${BASE_REF#refs/heads/}" HEAD 2>/dev/null || true)"
    if changed="$(changed_files "$base")"; then
      docs_only="$(is_docs_only "$changed")"
    fi
    ;;
  *)
    tier='full'
    marker_key="ci-passed-$tree"
    daemon_jobs="$(shards "$versions" 1)"
    integration_jobs="$(shards "$versions" "$full_integration_shards")"
    if [ "$EVENT_NAME" = push ]; then
      if [ "${FORCED:-false}" != true ] && changed="$(changed_files "${BASE_SHA:-}")"; then
        docs_only="$(is_docs_only "$changed")"
        deps_changed="$(is_deps_changed "$changed")"
        if [ -n "$changed" ] && [ "$docs_only" != true ]; then
          allow_merge_group_skip=true
        fi
      else
        deps_changed=true
      fi
    fi
    ;;
esac

echo "tree=$tree"
echo "tier=$tier"
echo "docs-only=$docs_only"
echo "deps-changed=$deps_changed"
echo "allow-merge-group-skip=$allow_merge_group_skip"
echo "mps-versions=$versions"
echo "marker-key=$marker_key"
echo "daemon-jobs=$daemon_jobs"
echo "integration-jobs=$integration_jobs"
