# Container images

The core and the web app are each shipped as a container image, for amd64 and arm64.
`.github/workflows/images.yml` builds them. Tool versions were checked on 29 November 2026.

## What happens

On every pull request, on `main` and every Monday:

1. Each image is built.
2. Syft lists what it contains, in CycloneDX form. The web app's bundled libraries are listed
   from `package-lock.json`, because they cannot be recognised once bundled.
3. The amd64 image is started, with a read-only file system. The core image first migrates the
   databases as the owner role (`migrate`), as a release does. Then it starts, reads the
   catalogue and must report ready, and its check of each database, as the core's own role
   there, must pass. The web app starts on its own.
4. Grype scans it. A **high or critical** vulnerability **that has a fix** fails the check.
   Before that, Grype must catch two planted vulnerabilities.

On `main` only, and only if both images passed:

5. The scanned image is copied to `ghcr.io/islam-mohammed/nitasi-core` and `-web`, tagged with
   the commit. It is not built again.
6. Its origin and its lists of contents are signed and stored beside it.

There is no signing key. The pipeline signs with a short-lived identity that GitHub issues to
that run (Sigstore, through GitHub artifact attestations). Because the repository is public, each
signature is also recorded in Sigstore's public log.

## Checking an image before using it

```sh
gh attestation verify oci://ghcr.io/islam-mohammed/nitasi-core@sha256:<digest> \
  --repo islam-mohammed/nitasi \
  --signer-workflow islam-mohammed/nitasi/.github/workflows/images.yml \
  --source-ref refs/heads/main

# The list of contents of one processor's image (use that image's own digest)
gh attestation verify oci://ghcr.io/islam-mohammed/nitasi-core@sha256:<amd64 digest> \
  --repo islam-mohammed/nitasi --predicate-type https://cyclonedx.org/bom
```

Nothing refuses an unsigned image yet. The cluster must be made to check signatures when
deployment is built.

## When the scan fails

`Image (core)` and `Image (web)` are required by the `Protect main` ruleset, so a failure stops
every merge into `main`.

| Where the vulnerability is | Fix |
| --- | --- |
| An Alpine package | Rebuild: packages are updated during every build |
| A base image | Take Dependabot's update |
| A Java or npm library | Update it |
| No fix has been released | An entry in `.github/security/grype.yaml` with a reason and an end date, approved by the owner. Grype does not expire entries, so remove it by that date |

Licences of the operating system packages are not checked.

## Technology records

| Technology | Used for | How far it scales | Cost to replace |
| --- | --- | --- | --- |
| Alpine Linux base images (Temurin JRE; Alpine's nginx) | Small images with quick security fixes | Not a limit at this size | Low: days. Change the base image and test |
| Syft 1.57.2 and Grype 0.122.1 | Listing and scanning images | Seconds per image | Low: days. Standard list format |
| GitHub artifact attestations | Signing without a key | Free for public repositories. A **private** repository needs GitHub Enterprise Cloud | Low to medium: about a week to sign with cosign instead, and to change what checks signatures |
| GitHub Container Registry | Holding images | Ample. Storage limits apply to private packages | Low: days. Any standard registry works |
| QEMU emulation | Updating packages in the arm64 image | Slows the arm64 part of a build | Low: use arm64 build machines |

## Updating the tools

Dependabot updates the base images and the GitHub Actions. It does **not** update Syft, Grype or
the emulator image. Change a version together with its SHA-256 or digest in `images.yml`.

## Visibility

The two packages on GitHub Container Registry are **public**: anyone can download them.
Observed on 29 November 2026 after the first publication. GitHub says a public package cannot
be made private again.

## Not done yet

- The arm64 images are built and scanned but never started.
- Copies in a registry inside each country, and any deployment.
