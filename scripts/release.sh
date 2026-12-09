#!/usr/bin/env bash
# Release automation. See docs/RELEASE.md.
# Usage: scripts/release.sh X.Y.Z [--dry-run] [--skip-tests] [--notes "text"]
#
# Uncommitted-changes policy: the tree must be clean EXCEPT for the release
# files (app/build.gradle.kts, CHANGELOG.md, docs/STATE.md). Those edits are
# included in the release commit. Anything else uncommitted aborts the run.
set -euo pipefail

VERSION="" DRY=0 SKIP_TESTS=0 NOTES=""
while [ $# -gt 0 ]; do
  case "$1" in
    --dry-run) DRY=1 ;;
    --skip-tests) SKIP_TESTS=1 ;;
    --notes) shift; NOTES="${1:?--notes needs text}" ;;
    -h|--help) sed -n 2,9p "$0"; exit 0 ;;
    -*) echo "unknown flag: $1" >&2; exit 2 ;;
    *) [ -z "$VERSION" ] || { echo "only one version allowed" >&2; exit 2; }; VERSION="$1" ;;
  esac
  shift
done

die() { echo "ERROR: $*" >&2; exit 1; }
# Preflight problems are only warnings in --dry-run so the plan can still be printed.
pre() { if [ "$DRY" = 1 ]; then echo "WARN (dry-run): $*" >&2; else die "$*"; fi; }
step() { echo "==> $*"; }
run() { if [ "$DRY" = 1 ]; then echo "[dry-run] $*"; else "$@"; fi; }

[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "usage: $0 X.Y.Z [--dry-run] [--skip-tests] [--notes \"text\"] (semver required)"
TAG="v$VERSION" BRANCH="release/$VERSION"
GRADLE_FILE=app/build.gradle.kts
RELEASE_FILES=("$GRADLE_FILE" CHANGELOG.md docs/STATE.md)

cd "$(git rev-parse --show-toplevel)"

step "Preflight"
command -v gh >/dev/null || die "gh not installed"
gh auth status >/dev/null 2>&1 || die "gh is not authenticated (gh auth login)"
[ "$(git rev-parse --abbrev-ref HEAD)" = master ] || pre "must start on master"
git fetch -q origin --tags
[ "$(git rev-parse HEAD)" = "$(git rev-parse origin/master)" ] || pre "local master differs from origin/master (pull/push first)"
if git status --porcelain | cut -c4- | grep -vxF -f <(printf '%s\n' "${RELEASE_FILES[@]}") | grep -q .; then
  git status --short
  pre "uncommitted changes outside: ${RELEASE_FILES[*]}"
fi
git rev-parse -q --verify "refs/tags/$TAG" >/dev/null && pre "tag $TAG already exists locally"
git ls-remote --exit-code --tags origin "refs/tags/$TAG" >/dev/null 2>&1 && pre "tag $TAG already exists on origin"
git rev-parse -q --verify "refs/heads/$BRANCH" >/dev/null && pre "branch $BRANCH already exists locally"
git ls-remote --exit-code --heads origin "$BRANCH" >/dev/null 2>&1 && pre "branch $BRANCH already exists on origin"

CUR_NAME=$(sed -n 's/^ *versionName = "\(.*\)"/\1/p' "$GRADLE_FILE")
CUR_CODE=$(sed -n 's/^ *versionCode = \([0-9]*\)/\1/p' "$GRADLE_FILE")
[ -n "$CUR_NAME" ] && [ -n "$CUR_CODE" ] || die "cannot parse versionName/versionCode in $GRADLE_FILE"
[ "$CUR_NAME" != "$VERSION" ] || die "versionName is already $VERSION"
NEW_CODE=$((CUR_CODE + 1))
echo "version: $CUR_NAME ($CUR_CODE) -> $VERSION ($NEW_CODE)"

HAS_ENTRY=0
grep -q "^## $VERSION\$" CHANGELOG.md && HAS_ENTRY=1
if [ "$HAS_ENTRY" = 0 ] && [ -z "$NOTES" ]; then
  die "CHANGELOG.md has no '## $VERSION' entry; add one or pass --notes \"text\""
fi
[ "$HAS_ENTRY" = 1 ] && [ -n "$NOTES" ] && die "CHANGELOG.md already has '## $VERSION'; drop --notes"

if [ "$SKIP_TESTS" = 1 ]; then step "Unit tests skipped (--skip-tests)"
else step "Unit tests"; run ./gradlew testDebugUnitTest --offline; fi

step "Create branch $BRANCH"
run git checkout -b "$BRANCH"

step "Bump version and changelog"
if [ "$DRY" = 1 ]; then
  echo "[dry-run] set versionName=\"$VERSION\", versionCode=$NEW_CODE in $GRADLE_FILE"
  [ -n "$NOTES" ] && echo "[dry-run] insert '## $VERSION' + notes into CHANGELOG.md"
  echo "[dry-run] set 'Last updated' line in docs/STATE.md"
else
  sed -i -E "s/^( *versionName = ).*/\1\"$VERSION\"/; s/^( *versionCode = ).*/\1$NEW_CODE/" "$GRADLE_FILE"
  if [ -n "$NOTES" ]; then
    awk -v v="$VERSION" -v n="$NOTES" 'BEGIN{d=0} /^## /&&!d{print "## " v "\n\n" n "\n"; d=1} {print}' CHANGELOG.md > CHANGELOG.md.tmp
    mv CHANGELOG.md.tmp CHANGELOG.md
  fi
  sed -i -E "s/^(\*\*Last updated:\*\*).*/\1 $(date +%F) (v$VERSION release)/" docs/STATE.md
fi

step "Commit and push"
MSG=$(printf 'v%s release\n\nCo-Authored-By: Claude Sonnet 5.5 <noreply@anthropic.com>' "$VERSION")
[ -n "${CLAUDE_SESSION_URL:-}" ] && MSG+=$(printf '\nClaude-Session: %s' "$CLAUDE_SESSION_URL")
run git add -- "${RELEASE_FILES[@]}"
run git commit -m "$MSG"
run git push -u origin "$BRANCH"

step "Open PR"
BODY="Release $TAG. Bumps versionName to $VERSION (versionCode $NEW_CODE) and updates CHANGELOG.md and docs/STATE.md.

Tag $TAG is created only after this PR is merged.

🤖 Generated with [Claude Code](https://claude.com/claude-code)"
[ -n "${CLAUDE_SESSION_URL:-}" ] && BODY+=$'\n\n'"$CLAUDE_SESSION_URL"
run gh pr create --base master --head "$BRANCH" --title "$TAG release" --body "$BODY"

step "Wait for CI checks"
if [ "$DRY" = 1 ]; then
  echo "[dry-run] gh pr checks $BRANCH --watch --fail-fast"
  echo "[dry-run] gh pr merge $BRANCH --merge   (never --admin)"
else
  sleep 10  # let checks register
  gh pr checks "$BRANCH" --watch --fail-fast || die "CI failed; PR left open. Fix, then continue manually (docs/RELEASE.md)"
  step "Merge (merge commit)"
  gh pr merge "$BRANCH" --merge || die "merge blocked; do NOT bypass branch protection. Report and stop."
fi

step "Pull master and tag the merge commit"
run git checkout master
run git pull --ff-only origin master
if [ "$DRY" = 1 ]; then
  echo "[dry-run] git tag $TAG   (on merge commit)"
else
  [ "$(git log -1 --format=%P | wc -w)" -ge 2 ] || die "HEAD of master is not a merge commit; refusing to tag"
  git tag "$TAG"
fi
run git push origin "$TAG"

step "Watch release workflow"
if [ "$DRY" = 1 ]; then
  echo "[dry-run] gh run watch <Release APK run for $TAG> --exit-status"
  echo "[dry-run] gh release view $TAG  (expect DictateAI-$TAG.apk)"
  exit 0
fi
RUN_ID=""
for _ in $(seq 1 30); do
  RUN_ID=$(gh run list --workflow release.yml --branch "$TAG" --limit 1 --json databaseId -q '.[0].databaseId // empty')
  [ -n "$RUN_ID" ] && break
  sleep 5
done
[ -n "$RUN_ID" ] || die "release run for $TAG not found"
gh run watch "$RUN_ID" --exit-status || die "release run failed (https://github.com/$(gh repo view --json nameWithOwner -q .nameWithOwner)/actions/runs/$RUN_ID). If it is a transient failure, re-run it with: gh run rerun $RUN_ID --failed"

step "Verify release asset"
gh release view "$TAG" --json assets -q '.assets[].name' | grep -qx "DictateAI-$TAG.apk" \
  || die "DictateAI-$TAG.apk not attached to release $TAG"
echo "Release $TAG done: $(gh release view "$TAG" --json url -q .url)"
