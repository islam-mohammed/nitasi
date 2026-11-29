# The web app, served as static files. Build from web/.
# Base images are pinned by digest; Dependabot proposes the updates.

# The result is the same on every processor, so it is built on the build machine's own.
FROM --platform=$BUILDPLATFORM node:26-alpine@sha256:6bd9ab43c0ec0190ca7b2d193906cb8b7edf6e7f4afa43ddeccd6452710bffb5 AS build
WORKDIR /work
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

# This image already runs as a user without privileges (101).
FROM nginxinc/nginx-unprivileged:stable-alpine@sha256:f5116ed4606f3eb015dd4a8e28cb9b351476dc0ad4bc6e9f93b19cec130cdf03
COPY nginx.conf /etc/nginx/conf.d/default.conf
COPY --from=build /work/dist/ /usr/share/nginx/html/
USER 101:101
EXPOSE 8080
