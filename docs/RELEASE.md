# RELEASE

Releases are tagged `vX.Y.Z` on the **merge commit on master**. The tag triggers `.github/workflows/release.yml` (tests, signed APK, GitHub release with `DictateAI-vX.Y.Z.apk`). `master` is protected: changes need a PR with a passing `build` check, merge style is a merge commit.

## Quick start
```
scripts/release.sh X.Y.Z [--dry-run] [--skip-tests] [--notes "### Fixed\n- ..."]
```
- Run from a clean `master` equal to `origin/master`. Requires `gh` authenticated.
- Uncommitted-changes policy: only `app/build.gradle.kts`, `CHANGELOG.md`, `docs/STATE.md` may be modified; they are included in the release commit. Anything else aborts.
- CHANGELOG is required: either add a `## X.Y.Z` section beforehand, or pass `--notes` (inserted above the newest entry). Missing entry fails the run. Passing `--notes` when the entry exists also fails.
- Steps: preflight (semver, gh auth, tag/branch not existing) -> `./gradlew testDebugUnitTest --offline` (skip with `--skip-tests`) -> branch `release/X.Y.Z` -> bump versionName, versionCode+1, CHANGELOG, STATE "Last updated" -> commit (trailers; `Claude-Session` only if `CLAUDE_SESSION_URL` is set) -> push -> PR -> `gh pr checks --watch` -> `gh pr merge --merge` -> `git checkout master && git pull` -> `git tag` on the merge commit -> push tag -> `gh run watch` -> verify the APK asset.
- `--dry-run` prints every step and changes nothing (preflight problems become warnings).

## Pitfalls
- Tag only after the merge, on master's merge commit. Never tag the branch commit (the script refuses if HEAD is not a merge commit).
- Never bypass protection (`--admin`). If checks fail or merge is blocked, stop and report.
- CI waits take minutes; `gh pr checks --watch` blocks. A docs-only PR still needs the `build` check.
- Release workflow can fail transiently (e.g. GitHub HTTP 500 at "Publish release", as with v0.3.0): `gh run rerun <id> --failed`; do not re-tag unless no release exists.
- Update `docs/STATE.md` (Known issues, Next steps) before running; the script only touches its "Last updated" line.

## Manual fallback
```
git checkout -b release/X.Y.Z
# edit app/build.gradle.kts (versionName, versionCode+1), CHANGELOG.md, docs/STATE.md
git commit -am "vX.Y.Z release"   # add Co-Authored-By / Claude-Session trailers
git push -u origin release/X.Y.Z
gh pr create --base master --title "vX.Y.Z release" --body "..."
gh pr checks --watch
gh pr merge N --merge
git checkout master && git pull --ff-only
git tag vX.Y.Z && git push origin vX.Y.Z
gh run watch            # Release APK run
gh release view vX.Y.Z  # DictateAI-vX.Y.Z.apk must be attached
```
