# Security scans

Every pull request is scanned by `.github/workflows/security.yml`. The same scans run on every
merge to `main` and every Monday, because an advisory can be published about code that has not
changed. Tool versions were checked on 29 November 2026.

## What runs

| Check | Tool | What it looks at |
| --- | --- | --- |
| `Code analysis (java-kotlin)`, `(javascript-typescript)`, `(actions)` | CodeQL 2.27.6, `security-extended` queries | The core, the web app and the pipeline files |
| `CodeQL` | GitHub code scanning | The findings of the three jobs above |
| `Secret detection` | gitleaks 8.30.1 | Every commit that leads to the one being checked |
| `Dependencies and licences` | OSV-Scanner 2.7.1, CycloneDX Gradle plugin 3.6.1 | Every direct and indirect dependency of the core and the web app, tests and build tools included |

The three `Code analysis` jobs pass when the analysis runs, even if it finds something. The
findings are judged by the separate `CodeQL` check, which by default fails on a new error or a
new high or critical security finding.

`Secret detection` and `Dependencies and licences` first scan a planted problem and fail if the
scanner misses it. The Java code analysis fails if it read no Kotlin. A scanner that has stopped
working therefore does not look like a clean result.

## Whether a failure blocks a merge

It does. All the checks above are required by the `Protect main` ruleset, which also refuses a
pull request with a CodeQL error or a high or critical security finding. See
[.github/rulesets](../.github/rulesets/README.md).

## When a check fails

Fix the cause first. An exception is a change in this repository, with a reason, that the owner
approves in a pull request.

| Failure | Fix | Exception, if there is no fix |
| --- | --- | --- |
| `CodeQL` | Change the code | The owner dismisses the finding in the repository's Security tab, with a reason |
| `Secret detection`, a real secret | **Revoke or replace the secret first** and tell the owner. Deleting it does not help: it stays in the history, and the repository is public | After it is revoked, add the finding's fingerprint to `.gitleaksignore` |
| `Secret detection`, not a secret | | Add the fingerprint to `.gitleaksignore`, with a comment saying why |
| A vulnerability | Update the dependency | An `IgnoredVulns` entry with an end date in `.github/security/osv-scanner.toml` |
| A licence | Use another library | A new line in `.github/security/allowed-licences.txt`, or a `PackageOverrides` entry if the scanner has the licence wrong |

## The licence rule

A dependency may carry only the licences listed in `.github/security/allowed-licences.txt`:
permissive ones, plus the weak copyleft EPL-2.0 and MPL-2.0. GPL, LGPL and AGPL are not on the
list. **No legal adviser has reviewed it.** It should be reviewed before software is first
installed at a customer's site.

## Technology records

| Technology | Why this one | How far it scales | Cost to replace |
| --- | --- | --- | --- |
| CodeQL | Follows data through Kotlin and TypeScript, and is free for a public repository | Time grows with the code; each language runs in parallel. A **private** repository would need an organisation on a paid GitHub plan and GitHub Code Security at $30 per active committer a month ([list price](https://github.com/security/plans)) | Low: days. Replace the job with another analyser that reports SARIF. Dismissed findings would need review again |
| gitleaks | Mature, small, runs entirely inside the pipeline | Reads the whole history on each run, which takes under a second today. Limit it to a pull request's commits if it becomes slow | Low: about a day |
| OSV-Scanner | One tool for vulnerabilities and licences in both languages | Hundreds of dependencies in seconds. Needs the public osv.dev and deps.dev services, and sends them package names and versions | Low: days. It reads standard dependency lists |
| CycloneDX Gradle plugin | Standard format that other scanners and customers can read | Grows with the number of dependencies | Low: about a day |

## Known limits of these tools

- **CodeQL follows new Kotlin releases late.** It supports up to 2.4.2x
  ([supported versions](https://codeql.github.com/docs/codeql-overview/supported-languages-and-frameworks/)).
  A Kotlin update past that is likely to fail `Code analysis (java-kotlin)`. Wait for CodeQL;
  do not remove the check.
- **The Kotlin compile of `Code analysis (java-kotlin)` needs more than Gradle's default memory.**
  CodeQL needs Kotlin compiled inside Gradle's own process, which ran on the default heap of
  512 MiB and was stopped for it about one run in six. `core/gradle.properties` states a heap of
  2 GiB and a metaspace of 512 MiB, with the measurement beside them. If the check fails with
  "garbage collector is thrashing" again, read that comment before running the job again.
- **gitleaks gets security fixes only.** Its author has moved to
  [Betterleaks](https://github.com/betterleaks/betterleaks), so gitleaks will not learn new kinds
  of token. GitHub's own secret scanning and push protection, which are on, cover the large
  providers. Look again when Betterleaks 2 is stable.
- **gitleaks skips some files by default,** among them lock files, the Gradle wrapper scripts,
  images and PDFs.
- **OSV-Scanner 2.7.1 cannot name Java packages from a CycloneDX file** when it looks up
  licences. `.github/security/sbom-to-lockfile.sh` works around this. Delete the script when a
  later version reads the file correctly.

## Considered and not chosen

- **Trivy:** its releases and GitHub Actions were
  [compromised in March 2026](https://github.com/advisories/GHSA-69fq-xp46-6x23).
- **GitHub's dependency review action:** it judges only what a pull request changes, and would
  need a second workflow to send the Gradle dependencies to GitHub.
- **Betterleaks:** its stable version 1 is about to be replaced by an incompatible version 2.

## Not covered yet

Container images are scanned separately; see [container-images.md](container-images.md).

- Gradle build plugins, and the images in `compose.yaml` and the dev container.
- Scans of a running system, and the independent penetration test before go-live.

## Updating the tools

Dependabot updates the GitHub Actions and the Gradle plugin. It does **not** update gitleaks or
OSV-Scanner. To update one, change its version and its SHA-256 together in `security.yml`; the
planted problems then show whether the new version still works.

```sh
gh api repos/gitleaks/gitleaks/releases/latest --jq '.assets[] | "\(.digest)  \(.name)"'
gh api repos/google/osv-scanner/releases/latest --jq '.assets[] | "\(.digest)  \(.name)"'
```

## The dependency list in the application

Spring Boot sees the CycloneDX plugin and packs the list into the application jar, under
`META-INF/sbom/`. The web endpoint that would serve it is not exposed. The list includes
test-only libraries, so narrow it before giving it to a customer as the contents of a release.
