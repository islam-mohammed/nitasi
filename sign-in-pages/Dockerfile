# Zitadel's sign-in pages (Login V2) with Nitasi's right-to-left change applied
# (docs/sign-in.md, "Our copy of the sign-in pages"). Build from the repository root:
#
#   docker build -f sign-in-pages/Dockerfile sign-in-pages -t nitasi/zitadel-login:v4.21.0
#
# Zitadel and the sign-in pages always run at the same version. To move to a new release, change
# ZITADEL_VERSION and ZITADEL_COMMIT here and in compose.yaml, and bring right-to-left.patch up to
# date (sign-in-pages/README.md).

ARG ZITADEL_VERSION=v4.21.0

FROM node:24-alpine AS build
ARG ZITADEL_VERSION
# The commit that the release tag points to. The build stops if the tag has moved.
ARG ZITADEL_COMMIT=09bc53d6b7ff8008fa412aa785abde111fe775dd
RUN apk add --no-cache git
WORKDIR /src
# Only what the sign-in pages need: their own source, the two packages they use, and the protocol
# definitions that one of those packages is generated from.
RUN git clone --quiet --depth 1 --branch "$ZITADEL_VERSION" --filter=blob:none --sparse https://github.com/zitadel/zitadel.git . \
 && git sparse-checkout set apps/login packages proto \
 && test "$(git rev-parse HEAD)" = "$ZITADEL_COMMIT"
COPY right-to-left.patch /patch/right-to-left.patch
RUN git apply --index --whitespace=nowarn /patch/right-to-left.patch
RUN corepack enable
# The release's own lock file decides every version, as it does for Zitadel's own image.
RUN pnpm install --frozen-lockfile --filter "@zitadel/login..."
ENV NEXT_TELEMETRY_DISABLED=1
RUN pnpm exec nx build @zitadel/login

# The release's own image, so that its settings, user and entry point stay Zitadel's. Only the
# application is replaced.
FROM ghcr.io/zitadel/zitadel-login:${ZITADEL_VERSION}
COPY --from=build --chown=nextjs:nodejs /src/apps/login/.next/standalone ./
