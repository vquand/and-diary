---
name: pr-merged
description: After the user says a pull request is merged ("PR 28 is merged", "merged it"), switch to main, pull the merged code, and deploy the sync Worker to Cloudflare when the merge changed it. Use whenever the user reports a merge in this repo.
---

# A PR was merged

## 1. Confirm the merge

With a number:

```sh
gh pr view <number> --json number,state,mergedAt,headRefName,mergeCommit -q '"#\(.number) \(.state) \(.mergedAt) \(.headRefName) \(.mergeCommit.oid)"'
```

No number: run the same command without `<number>`; it finds the PR of the current branch. On `main` or a branch without a PR, list recent ones with `gh pr list --state all --limit 5` and take the one this session worked on; ask if that is unclear.

Anything but `MERGED` (still `OPEN`, or `CLOSED` without merging): stop and tell the user. Keep the merge commit id as `M` for the steps below.

## 2. Switch to main and pull

The working tree often holds other sessions' uncommitted work. Never `git reset --hard`, `git checkout -- .`, `git stash`, or `git clean`.

```sh
git status --short
git checkout main
git pull --ff-only
git merge-base --is-ancestor <M> HEAD   # main must now contain the merge
```

- `git checkout main` refuses because an uncommitted change would be overwritten: stop and show the user which files. Do not move them yourself.
- `--ff-only` refuses (local main has its own commits): stop and tell the user.
- Delete the merged branch only if it exists here: `git show-ref --verify --quiet refs/heads/<headRefName> && git branch -d <headRefName>`. Use `-d`, never `-D`: it refuses if anything on the branch is not merged.
- If `git branch -d` says the branch is not merged, a commit was pushed after the merge and missed main. Tell the user and offer a new PR with it (`git cherry-pick`), as happened with PR 28.

## 3. Deploy the sync Worker if the merge touched it

What the merge changed, from the merge commit itself (works even if main was pulled earlier):

```sh
git diff --name-only <M>^1 <M> -- sync-worker assets/stickers assets/washi assets/fonts assets/hanzi/convert.txt.gz .github/workflows/deploy-worker.yml
```

Nothing listed: no deploy. Say so.

Something listed:

1. If `gh secret list` shows `CLOUDFLARE_API_TOKEN`, GitHub Actions deploys it (`.github/workflows/deploy-worker.yml`). Do not deploy again. Find the run for this commit: `gh run list --workflow deploy-worker.yml --commit <M> --json databaseId,headSha,status`. It can take a minute to appear; retry a few times. Confirm `headSha` is `M`, then `gh run watch <databaseId> --exit-status`. Report the result.
2. Otherwise deploy from this computer, in `sync-worker/`:
   - Stop and ask the user if `git status --short -- sync-worker assets/stickers assets/washi assets/fonts assets/hanzi/convert.txt.gz` lists anything: a local deploy ships the working tree, so another session's uncommitted files would go live.
   - No `wrangler.jsonc` (it is gitignored, the user's own): stop and point the user to `scripts/setup.sh`.
   - Compare `wrangler.jsonc` with `wrangler.example.jsonc`. Bring across the example's `build`, `assets`, `compatibility_date`, and `compatibility_flags` when they differ. Never touch `database_id`, `bucket_name`, `name`, or anything else.
   - `npm ci`, `npm test`, then `npx tsc --noEmit -p .` (tests strip types without checking them). Stop if either fails.
   - `CI=1 npx wrangler d1 migrations apply DB --remote`. `CI=1` skips the confirmation prompt, which would otherwise hang or skip a new migration.
   - `npm run deploy`. If wrangler says the login expired or scopes are missing, ask the user to run `! npx wrangler login`, then retry.
3. Check it is live, with the Worker URL from `diary.sync.url` in `local.properties`. Never print the token.
   - A file under `sync-worker/web/<p>` is served at `<url>/<p>`; check it has the new content.
   - A file under `assets/<p>` is copied to `web/art/` and served at `<url>/art/<p>`.
   - Server-only changes (`src/`, `migrations/`, the workflow) are not served as files. Check `<url>/v1/health` returns 200, sending the token on stdin as `scripts/setup.sh` does: `printf 'Authorization: Bearer %s' "$TOKEN" | curl -s -o /dev/null -w '%{http_code}' -H @- "$URL/v1/health"`.
4. Tell the user the browser may still hold old files: one Ctrl+Shift+R fixes that.

## 4. Report

One short message: the PR and when it merged, the commit main is at, whether the Worker deployed (and how), and anything that stopped the steps.
