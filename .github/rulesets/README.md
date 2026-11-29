# Branch and tag rules

The rules that protect `main` and the release tags, kept here as files so that a change to them
arrives as a pull request like any other change, and so that an auditor can read the controls
without an administrator's access to the repository settings.

**GitHub does not read these files.** They are the record and the import source; the rules
themselves live in the repository settings. After changing a file here, apply it (below) and say in
the pull request that you have.

| File | Applies to | GitHub ruleset | Id |
| --- | --- | --- | --- |
| `main.json` | the default branch | `Protect main` | 28302759 |
| `release-tags.json` | tags matching `v*` | `Protect release tags` | 28313311 |

Both are applied and active. The ids are what the apply commands below need.

On a **tag** ruleset the `update` rule takes no parameters.
`update_allows_fetch_and_merge` is documented for branches, and GitHub drops it from a tag
ruleset, so the file does not carry it.

## What `main.json` enforces

- **A pull request is required.** Nothing can be pushed straight to `main`.
- **The pipeline must pass.** These checks must all succeed, each pinned to GitHub Actions by
  `integration_id`, so no other app can report a passing check in its place:
  - `Core (build, module boundaries, PostgreSQL)` and `Web (lint, types, tests, build)`
  - `Code analysis (java-kotlin)`, `Code analysis (javascript-typescript)` and
    `Code analysis (actions)`
  - `Secret detection` and `Dependencies and licences`
  - `Image (core)` and `Image (web)`, which build, start and scan the container images
- **CodeQL must report, and report nothing serious.** A pull request waits for CodeQL results
  and cannot merge with a CodeQL error or a high or critical security finding.
- **A new advisory stops every merge.** If a vulnerability is published for a dependency in
  use, `Dependencies and licences` or an image check fails on every pull request until the cause is
  updated or an exception is approved. See [the security scans](../../docs/security-scans.md)
  and [the container images](../../docs/container-images.md).
- **Renaming a job means changing this file.** A required check that no job reports leaves
  every pull request waiting.
- **A pull request must be up to date with `main` before it merges**
  (`strict_required_status_checks_policy`), so what was tested is what lands.
- **Review threads must be resolved** before a merge.
- **An approval is dismissed when new commits are pushed**, so an approval always refers to the
  code that merges.
- **`main` cannot be deleted or force-pushed.**
- **Nobody bypasses any of this.** `bypass_actors` is empty, which includes the owner. Rulesets
  have no "except administrators" setting; an exemption would have to be added here explicitly.

## What `release-tags.json` enforces

A release is the second of the two human approvals (`docs/architecture.md`), but until now nothing
protected the thing a release points at. A `v*` tag cannot be **deleted** or **moved** to a
different commit once it exists, and cannot be force-pushed.

Creating a `v*` tag is deliberately still allowed: that is how the owner cuts a release. What the
rule removes is the ability to quietly re-point a released version at different code afterwards.

## Deliberately not enforced

These are off on purpose. Each one would be wrong today and right later.

- **Required approvals (`required_approving_review_count: 0`).** GitHub does not let anyone approve
  their own pull request. With one human on the repository, requiring an approval would make it
  impossible for the owner to merge their own work — see #5, which the owner wrote. The owner's
  merge, clicked or asked of Claude, is the first of the two approvals (`CLAUDE.md`). Raise
  this to `1` on the day a second human can review.
- **Code owner review (`require_code_owner_review: false`).** `.github/CODEOWNERS` currently names
  only the owner, so turning this on would deadlock in the same way. This is the switch that will
  make "a clinical advisor approves any change to a clinical workflow" a rule the repository
  enforces instead of a rule people remember: add the advisors to `CODEOWNERS` per module, then
  turn it on.
- **Signed commits (`required_signatures`).** This is the real remaining gap. `CLAUDE.md` has every
  commit authored as the owner from any clone, and an author field is only a string — it proves
  nothing about who wrote the commit. Signatures would. It is off only because turning it on
  rejects every unsigned commit immediately, which would stop all local work until signing is set
  up. It needs the owner's decision and a short setup, not a quiet switch.
- **Linear history.** The repository merges pull requests with merge commits, which this would
  forbid.

## Applying a change

`main.json` updates the existing ruleset; it must be a `PUT` to that ruleset's id, because a `POST`
would create a second, overlapping ruleset.

```sh
# Find the ids
gh api repos/islam-mohammed/nitasi/rulesets --jq '.[] | "\(.id)\t\(.name)"'

# Update the branch rules (28302759 is "Protect main")
gh api --method PUT repos/islam-mohammed/nitasi/rulesets/28302759 \
  --input .github/rulesets/main.json
```

A ruleset that does not exist yet is created with `POST`. Create it **disabled** first, read it
back, and only then set it to `active` — a repository ruleset cannot be created in GitHub's
`evaluate` (dry-run) mode, so this is the closest thing to a rehearsal:

```sh
# 1. Create it inactive
node -e "const f='.github/rulesets/release-tags.json',fs=require('fs');\
const r=JSON.parse(fs.readFileSync(f,'utf8'));r.enforcement='disabled';\
process.stdout.write(JSON.stringify(r))" > /tmp/ruleset.json
gh api --method POST repos/islam-mohammed/nitasi/rulesets --input /tmp/ruleset.json

# 2. Read it back and check it says what you meant, then turn it on
gh api --method PUT repos/islam-mohammed/nitasi/rulesets/NEW_ID \
  --input .github/rulesets/release-tags.json
```

## If a rule ever blocks something urgent

Nobody can bypass these rules, so there is no override to reach for. The owner, as an
administrator, can set a ruleset's `enforcement` to `disabled`, do what is needed, and turn it back
on. That is a deliberate, visible act and it appears in the repository's audit log — which is the
point.
