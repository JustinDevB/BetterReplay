# Repository workflow

| Branch | Purpose | What goes into it |
| --- | --- | --- |
| `dev` | Default branch for development and Modrinth alphas | Feature, fix, and documentation PRs; release preparation; changes synced back from `master` |
| `master` | Stable release branch | Planned release PRs from `dev` and urgent hotfix PRs based on `master` |

Examples use `upstream` for `JustinDevB/BetterReplay` and `origin` for your fork. Check with `git remote -v` before pushing. If you're working in a direct clone, use the remote that points to the original repository in place of `upstream`.

## Everyday contributions

```sh
git fetch upstream
git switch -c fix/example upstream/dev
```

Make and test your changes, update `[Unreleased]` in [`CHANGELOG.md`](../CHANGELOG.md), and push the branch to your fork. Open the PR with **base repository `JustinDevB/BetterReplay`, base branch `dev`**. If GitHub chose `master`, use the base branch dropdown to switch to `dev`. Wait for CI to pass before merging.

Use [Scoped Commits](https://scopedcommits.com/) for new commits, including the final commit when squashing a PR into `dev`: `<scope>: <short description>`, for example `storage: bound replay decoding allocations`. Use the subsystem or area affected as the scope. Merge commits, Git-generated reverts, and release merge titles can keep their usual format.

The [alpha workflow](../.github/workflows/publish-dev.yml) runs on pushes to `dev`. It reads the base version from `pom.xml`, uses `[Unreleased]` for the Modrinth changelog, and finds the next available `X.Y.Z-alpha.N` number. It refuses to publish alphas for a base version already published as stable on Modrinth. A docs-only merge follows the same trigger.

## Planned stable release

This example releases **`1.6.0`**. First prepare the release on `dev`, then merge `dev` into `master`, then **push a tag to publish to Modrinth**. Merging the PR alone does not publish a stable release.

### 1. Prepare the release on `dev`

Check that `pom.xml` on `dev` already says `<version>1.6.0</version>`. It should have been set when the previous stable release wrapped up. If it doesn't match the version you intend to tag, resolve that before continuing.

The release-prep PR normally only changes `CHANGELOG.md`. Open it against `dev`:

- In `CHANGELOG.md`, keep the `## [Unreleased]` heading. Move the notes for this release under a new dated heading below it, such as `## [1.6.0] - 2026-12-20` (use the actual release date). That section must contain the release notes; the publish job fails if it is missing or empty.
- At the bottom of `CHANGELOG.md`, update the comparison links. If the previous tag was `v1.5.2`, the first two links should look like this:

  ```markdown
  [Unreleased]: https://github.com/JustinDevB/BetterReplay/compare/v1.6.0...HEAD
  [1.6.0]: https://github.com/JustinDevB/BetterReplay/compare/v1.5.2...v1.6.0
  ```

Run `mvn clean install` and wait for the PR checks to pass. When merging the prep PR, use [`[skip ci]`](#skip-an-alpha-for-a-maintenance-merge) in the final commit message if you want to skip the alpha. Do this if `[Unreleased]` is now empty. Hold unrelated merges into `dev` until the version-bump PR in step 4 is merged.

### 2. Merge `dev` into `master` on GitHub

1. If a hotfix went into `master` and is missing from `dev`, [sync it back first](#sync-master-back-into-dev).
2. In the upstream repository, go to **Pull requests → New pull request**. Set **base: `master`** and **compare: `dev`**. The base is where the changes will go. Title the PR `Release 1.6.0`.
3. Review **Files changed**, including `pom.xml` and `CHANGELOG.md`. If you see changes you don't want to release, stop before merging. Once CI passes, choose **Create a merge commit**, then confirm the merge.
4. On the merged PR, click the commit linked in the merge notice. Copy its full commit ID (the SHA). This is the commit you'll tag in the next step.

### 3. Tag the release and verify Modrinth

Run these commands from your clone. Replace `RELEASE_COMMIT_SHA` with the commit ID copied from the merged PR. If your clone uses `origin` for `JustinDevB/BetterReplay`, use `origin` instead of `upstream`.

```sh
git fetch upstream
git show --stat RELEASE_COMMIT_SHA
```

Check that `git show` displays the release merge you just made on `master`. Then create and push the tag, using the same commit ID:

```sh
git tag -a v1.6.0 RELEASE_COMMIT_SHA -m "Release 1.6.0"
git push upstream refs/tags/v1.6.0
```

The last command sends the tag to GitHub and starts the [stable publishing workflow](../.github/workflows/publish-main.yml).

In GitHub, open **Actions → Publish Release** and check that the run for `v1.6.0` succeeds. Then confirm that the [Modrinth versions page](https://modrinth.com/plugin/betterreplay/versions) lists `1.6.0` as a release. If a run fails, read the error. Rerun it if the tagged files are correct; if they need changes, prepare a new version instead of moving the tag.

### 4. Open a PR to set the next version on `dev`

Do this right after verifying the stable release, before merging new work into `dev`:

1. Start a [sync branch from `dev` and merge `master` into it](#sync-master-back-into-dev). Before pushing the branch, update the project version in `pom.xml` to the next planned stable version. For example, after releasing `1.6.0`, set it to `1.7.0` for a compatible feature release or `2.0.0` for a breaking release. Keep any new notes under `[Unreleased]`.
2. Push the branch and open a PR against `dev`. For example, title it `release: start 1.7.0 development`. This one PR records the release merge in `dev` and sets the version for the next development cycle.
3. Once PR checks pass, choose **Create a merge commit** and add [`[skip ci]`](#skip-an-alpha-for-a-maintenance-merge) to the **final merge commit message**. This prevents a Modrinth **alpha** from publishing just because the version changed. Do not create a tag for this PR. The first later merge with an `[Unreleased]` entry can publish `1.7.0-alpha.1`.

For a major-version bump, check [planned removals](DEPRECATIONS.md) before changing `pom.xml`. For `2.0.0`, complete the [legacy JSON removal checklist](DEPRECATIONS.md#legacy-json-replay-storage) and the [LZ4 removal checklist (#99)](https://github.com/JustinDevB/BetterReplay/issues/99) before or as part of the version-bump PR.

### Keep the stable history easy to read

`git log --first-parent --oneline upstream/master` shows one entry per release merge while keeping the underlying development commits available. Give the merge a clear release title. If a maintainer chooses to squash a release instead, **merge `master` back into `dev` with a real merge commit afterward**; the squash copies changes without recording the shared history, so the next release PR can appear to include already-released work.

## Urgent stable hotfix

1. Create `hotfix/<short-name>` from the latest `upstream/master`, so the patch doesn't include unfinished `dev` work.
2. Make and test the fix. Bump the patch version and add its dated changelog section and comparison link. Open a PR from your hotfix branch to upstream `master`.
3. After review and passing CI, merge the PR. [Tag the resulting commit and verify Modrinth](#3-tag-the-release-and-verify-modrinth), using the hotfix version in place of `1.6.0`.
4. Sync `master` back into `dev` promptly. If `pom.xml` conflicts, retain the intended development version; if that version is now published as stable, choose the next development version. Keep both the hotfix release notes and any pending `[Unreleased]` entries.

## Sync `master` back into `dev`

There is no automatic sync. Start from upstream `dev` and merge upstream `master` into a temporary branch:

```sh
git fetch upstream
git switch -c sync/master-into-dev upstream/dev
git merge upstream/master
```

If there are conflicts, resolve and commit them first. If this sync also bumps the development version after a release, commit that change now. Then push:

```sh
git push -u origin sync/master-into-dev
```

Open a PR against upstream `dev` and select **Create a merge commit**. After it merges, verify that `dev` contains all of `master`:

```sh
git fetch upstream
git rev-list --left-right --count upstream/master...upstream/dev
```

The first count should be `0`; the second counts commits only on `dev`.

### Skip an alpha for a maintenance merge

Let PR checks run normally. To skip the push workflows for a release-prep, history-sync, or version-only merge, add `[skip ci]` to the **final merge commit message** in GitHub. Putting it only in an earlier branch commit does not make the final merge push skip CI. Leave it out when you intend to publish an alpha. This does not control the separate tag-triggered stable workflow.

## GitHub settings for the owner

- Keep `dev` as the default branch so new PRs target it by default.
- Protect `dev` and `master` against force pushes and deletion. Require PRs, review, and passing CI.
- Keep **Create a merge commit** enabled, and leave linear history requirements off for both branches so release and sync PRs can preserve ancestry.
- Keep `master` open to reviewed hotfix PRs. Do not require every PR to `master` to come from `dev`.
