# The web app, served as static files. Build from web/.
# Base images are pinned by digest; Dependabot proposes the updates. See docs/container-images.md.

# The result is the same on every processor, so it is built on the build machine's own.
FROM --platform=$BUILDPLATFORM node:26-alpine@sha256:6bd9ab43c0ec0190ca7b2d193906cb8b7edf6e7f4afa43ddeccd6452710bffb5 AS build
WORKDIR /work
COPY package.json package-lock.json ./
RUN npm ci
COPY . .
RUN npm run build

# Alpine's own nginx package, because its security fixes arrive before new nginx images do.
FROM alpine:3.24@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf
RUN apk upgrade --no-cache && apk add --no-cache nginx
COPY nginx.conf /etc/nginx/nginx.conf
COPY --from=build /work/dist/ /usr/share/nginx/html/
# Not root. A number, so that Kubernetes can verify it.
USER 101:101
EXPOSE 8080
CMD ["nginx", "-e", "/dev/stderr", "-g", "daemon off;"]
