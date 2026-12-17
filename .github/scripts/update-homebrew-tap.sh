#!/usr/bin/env bash
# Renders a Homebrew formula for mops or mops-edge and pushes a normal commit to the Homebrew tap repository.
#
# Environment:
#   FORMULA_NAME  "mops" or "mops-edge".
#   VERSION       Release version, e.g. "0.4.0" or "0.4.0-edge.202612171345".
#   DOWNLOAD_URL  HTTPS URL of the ZIP distribution archive.
#   SHA256        Lowercase 64-character SHA-256 hex digest of the archive.
#   TAP_REPO      Optional. Target GitHub repository (default: specificlanguages/homebrew-tap).
#   TAP_TOKEN     GitHub token with Contents write access to TAP_REPO (required unless DRY_RUN=true).
#   DRY_RUN       Optional. When "true", print the rendered formula and exit without cloning or pushing.
set -euo pipefail

: "${FORMULA_NAME:?FORMULA_NAME is required}"
: "${VERSION:?VERSION is required}"
: "${DOWNLOAD_URL:?DOWNLOAD_URL is required}"
: "${SHA256:?SHA256 is required}"

TAP_REPO="${TAP_REPO:-specificlanguages/homebrew-tap}"
DRY_RUN="${DRY_RUN:-false}"

case "$FORMULA_NAME" in
  mops)
    class_name="Mops"
    conflict_name="mops-edge"
    version_line=""
    ;;
  mops-edge)
    class_name="MopsEdge"
    conflict_name="mops"
    version_line="  version \"${VERSION}\""
    ;;
  *)
    echo "Unsupported FORMULA_NAME: $FORMULA_NAME (expected 'mops' or 'mops-edge')" >&2
    exit 1
    ;;
esac

if [[ ! "$SHA256" =~ ^[0-9a-f]{64}$ ]]; then
  echo "Invalid SHA256 digest: $SHA256" >&2
  exit 1
fi

render_formula() {
  cat <<EOF
class ${class_name} < Formula
  desc "CLI for inspecting, editing, building, and testing JetBrains MPS projects"
  homepage "https://github.com/specificlanguages/mops"
  url "${DOWNLOAD_URL}"
EOF
  if [[ -n "$version_line" ]]; then
    printf '%s\n' "$version_line"
  fi
  cat <<EOF
  sha256 "${SHA256}"
  license "Apache-2.0"

  depends_on "openjdk"

  conflicts_with "${conflict_name}", because: "both install the \`mops\` binary"

  def install
    libexec.install Dir["*"]
    (bin/"mops").write_env_script libexec/"bin/mops", Language::Java.overridable_java_home_env
  end

  test do
    assert_match "mops #{version}", shell_output("#{bin}/mops --version")
  end
end
EOF
}

if [[ "$DRY_RUN" == "true" ]]; then
  render_formula
  exit 0
fi

if [[ -z "${TAP_TOKEN:-}" ]]; then
  echo "TAP_TOKEN is required to push formula updates to ${TAP_REPO}." >&2
  exit 1
fi

workdir="$(mktemp -d)"
cleanup() {
  rm -rf "$workdir"
}
trap cleanup EXIT

basic_auth="$(printf 'x-access-token:%s' "$TAP_TOKEN" | base64 | tr -d '\n')"
git_auth=(-c "http.https://github.com/.extraheader=AUTHORIZATION: basic ${basic_auth}")

git "${git_auth[@]}" clone --depth 1 "https://github.com/${TAP_REPO}.git" "$workdir/tap"
cd "$workdir/tap"

mkdir -p Formula
formula_path="Formula/${FORMULA_NAME}.rb"
render_formula > "$formula_path"

if [[ -z "$(git status --porcelain -- "$formula_path")" ]]; then
  echo "${formula_path} is already up to date for ${VERSION}."
  exit 0
fi

git config user.name "github-actions[bot]"
git config user.email "41898282+github-actions[bot]@users.noreply.github.com"
git add "$formula_path"
git commit -m "Update ${FORMULA_NAME} to ${VERSION}"
git "${git_auth[@]}" push origin HEAD
