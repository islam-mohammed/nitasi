# The web app, served as static files. Build from web/.
# Base images are pinned by digest; Dependabot proposes the updates. See docs/container-images.md.

# The result is the same on every processor, so it is built on the build machine's own.
FROM --platform=$BUILDPLATFORM node:26-alpine@sha256:86e5f875d14818ce8131f24a3e8936c20694140045b8f03b645e60534852424e AS build
WORKDIR /work
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

# Alpine's own nginx package, because its security fixes arrive before new nginx images do.
FROM alpine:3.25@sha256:deacde40308b959536d03736c06b3d40e090189155a25fe244ec5c606cf9dc2e
RUN apk upgrade --no-cache && apk add --no-cache nginx
COPY nginx.conf /etc/nginx/nginx.conf
COPY --from=build /work/dist/ /usr/share/nginx/html/
# Not root. A number, so that Kubernetes can verify it.
USER 101:101
EXPOSE 8080
CMD ["nginx", "-e", "/dev/stderr", "-g", "daemon off;"]
