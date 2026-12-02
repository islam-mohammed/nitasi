# Our copy of Zitadel's sign-in pages

Zitadel's sign-in pages (Login V2, `apps/login` in [zitadel/zitadel](https://github.com/zitadel/zitadel))
do not read right to left in Arabic: `<html>` carries no `dir`, and the layout uses physical classes
(`ml-4`, `pr-2`, `text-left`, `space-x-4`). Decision 4 of [docs/sign-in.md](../docs/sign-in.md#decisions)
is to keep Zitadel's own pages and add the change, rather than write the sign-in flows ourselves.

This folder is that change, and nothing else:

| File | What it is |
| --- | --- |
| `right-to-left.patch` | The whole change to the pages, as one patch against the release's source. 42 files, about 100 lines changed, almost all of them one word swapped for its logical twin |
| `Dockerfile` | Fetches the release's source at a pinned commit, applies the patch, builds the pages as Zitadel does, and puts them into the release's own image, so that its settings, user and entry point stay Zitadel's |
| `UPSTREAM.md` | The text to offer the change back to Zitadel, and where it stands there |

`compose.yaml` builds the image as `nitasi/zitadel-login:v4.21.0` on a developer machine and in the
pipeline. The first build takes about four minutes; Docker reuses its steps afterwards. Production
builds the same file (P1-29).

## What the patch changes

1. **Direction and language.** `<html lang dir>` come from the active language (`getLocale()`), as
   `ar`, `fa`, `he` and `ur` are right to left. Every other language is untouched.
2. **Logical classes.** `ml-`/`mr-`/`pl-`/`pr-` become `ms-`/`me-`/`ps-`/`pe-`, `left-`/`right-`
   become `start-`/`end-`, `text-left` becomes `text-start`. `space-x-N` gets `rtl:space-x-reverse`,
   and the one arrow icon `rtl:rotate-180`.
3. **Names, codes, numbers and addresses stay left to right** inside Arabic text: every text field
   is laid out left to right and sits at the reading start of the line (`globals.scss`), and the
   signed-in name, the authenticator URI and the address bar carry `dir="ltr"`.

Test files of the pages are not changed, so Zitadel's own tests still describe the patched code.

Colours and the logo are not in the patch: they are the instance's branding, which the command that
creates a tenant sets from the design tokens (`SignInInstances.configure`, docs/sign-in.md).

## Bringing it up to date with a Zitadel release

Zitadel and the pages always run at the same version (docs/sign-in.md, decision 10; a security
release of the pages is brought over within the times there).

1. In `Dockerfile` change `ZITADEL_VERSION` and `ZITADEL_COMMIT` (the commit the tag points to:
   `git ls-remote https://github.com/zitadel/zitadel refs/tags/vX.Y.Z^{}`), and the versions in
   `compose.yaml`.
2. Try the patch against the new source:

   ```sh
   git clone --depth 1 --branch vX.Y.Z https://github.com/zitadel/zitadel.git /tmp/zitadel
   cd /tmp/zitadel && git apply --check /path/to/nitasi/sign-in-pages/right-to-left.patch
   ```

   If it applies, build and run the tests. If not, `git apply --reject` shows which hunks to redo.
3. Find what is new that the patch does not cover. From `apps/login` of the new release:

   ```sh
   grep -rnE "\b(ml|mr|pl|pr|left|right)-|text-left|text-right|space-x-" src --include=*.tsx --include=*.scss | grep -v test
   ```

   Every hit in a non-test file that the patch does not change is a new physical class.
4. Make the patch again from a checkout with the change applied: `git diff > right-to-left.patch`.
5. `docker compose build zitadel-login`, then `./gradlew integrationTest -Plocal`: the sign-in
   pages test (Arabic right to left, English left to right) fails if the change is gone.

When Zitadel takes the change ([UPSTREAM.md](UPSTREAM.md)), delete the patch, and the `Dockerfile`
with it: `compose.yaml` goes back to `ghcr.io/zitadel/zitadel-login`.

## How far this scales and what it costs to replace

- **Scale.** The patch changes what the pages draw, not how many they serve. They are the release's
  own Next.js server, stateless, so more copies are added behind the gateway as for the release's
  own image; Zitadel sizes them with its own (about 512 MB and under one core a copy).
- **Cost of a build.** One more image to build and scan in the pipeline (about 4 minutes, uncached).
  The build needs the network (GitHub for the source, npm for the libraries) and, until the pipeline
  keeps a cache, takes that long at every build.
- **To replace.** Low: days. Drop the patch and use Zitadel's image (if Zitadel took the change), or
  write the pages ourselves against Zitadel's Session API, which is the larger job that decision 4
  avoided: the flows for passwords, passkeys, second factors and recovery codes.
- **Not done.** The pages' font (Lato) has no Arabic letters, so a browser draws Arabic in its own
  face. Zitadel's branding takes a font file (`fontUrl`); choosing Nitasi's Arabic face belongs to the
  design system (P1-22).
