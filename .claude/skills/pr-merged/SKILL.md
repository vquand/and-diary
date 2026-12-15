---
name: pr-merged
description: After the user says a pull request is merged ("PR 28 is merged", "merged it"), switch to main, pull the merged code, and deploy the sync Worker to Cloudflare when the merge changed it. Use whenever the user reports a merge in this repo.
---

# A PR was merged

## 1. Confirm the merge

```sh
gh pr view <number> --json state,mergedAt,headRefName,mergeCommit -q '.state+" "+.headRefName+" "+.mergeCommit.oid'
```

No number given: `gh pr list --state merged --limit 3` and take the one this session worked on. If it says `OPEN` or `CLOSED` (not merged), stop and tell the user.

## 2. Switch to main and pull

The working tree often holds other sessions' uncommitted work. Never `git reset --hard`, `git checkout -- .`, `git stash`, or `git clean`.

```sh
git status --short
old=$(git rev-parse main)
git checkout main
git pull --ff-only
```

- `git checkout main` refuses because an uncommitted change would be overwritten: stop and show the user which files. Do not move them yourself.
- `--ff-only` refuses (local main has its own commits): stop and tell the user.
- Then delete the merged branch locally with `git branch -d <headRefName>`. Use `-d`, never `-D`: it refuses if anything on the branch is not merged.

## 3. Deploy the sync Worker if the merge touched it

```sh
git diff --name-only "$old" HEAD -- sync-worker assets/stickers assets/washi assets/fonts assets/hanzi/convert.txt.gz .github/workflows/deploy-worker.yml
```

Nothing listed: no deploy. Say so.

Something listed:

1. If `gh secret list` shows `CLOUDFLARE_API_TOKEN`, GitHub Actions deploys it (`.github/workflows/deploy-worker.yml`). Do not deploy again. Watch that run instead: `gh run list --workflow deploy-worker.yml --limit 1`, then `gh run watch <id> --exit-status`. Report the result.
2. Otherwise deploy from this computer, in `sync-worker/`:
   - Compare the `build` command in `wrangler.jsonc` (gitignored, the user's own) with `wrangler.example.jsonc`. If the example's is newer, copy only that `build.command` line across. Never touch `database_id`, `bucket_name`, or anything else.
   - `npm ci`, then `npm test`. Stop if a test fails.
   - `npx wrangler d1 migrations apply DB --remote` (it does nothing when no migration is new).
   - `npm run deploy`. If wrangler says the login expired or scopes are missing, ask the user to run `! npx wrangler login`, then retry.
3. Check it is live: fetch a file the merge changed from the Worker URL (`diary.sync.url` in `local.properties`, never print the token) and confirm it has the new content. Any asset is served at its path under `web/`, e.g. `<url>/song.js`.
4. Tell the user the browser may still hold old files: one Ctrl+Shift+R fixes that.

## 4. Report

One short message: the PR, the commit main is at, whether the Worker deployed (and how), and anything that stopped the steps.
