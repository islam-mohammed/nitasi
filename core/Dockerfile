# The core service. Build the jar first (./gradlew bootJar), then build this from core/.
# The base image is pinned by digest; Dependabot proposes the updates.

# Splitting the jar is the same on every processor, so it runs on the build machine's own.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89 AS layers
WORKDIR /work
COPY build/libs/*.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --destination out

FROM eclipse-temurin:25-jre-alpine@sha256:69c2a26e9894016e274c880fa542956d005b3755f84db765145185e87405bd89
# Fixes that Alpine has published since the base image was made. The image is built once and the
# same bytes are scanned and published.
RUN apk upgrade --no-cache
WORKDIR /app
# Libraries change less often than our code, so they come first and are reused between builds.
COPY --from=layers /work/out/dependencies/ ./
COPY --from=layers /work/out/spring-boot-loader/ ./
COPY --from=layers /work/out/snapshot-dependencies/ ./
COPY --from=layers /work/out/application/ ./
# Not root. A number, so that Kubernetes can verify it.
USER 10001:10001
# 8080 serves tenants through the gateway; 8081 is health, for the platform only.
EXPOSE 8080 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
