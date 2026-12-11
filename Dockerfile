# Runtime image for Open Message Bridge.
# Build the jar first:  mvn package -DskipTests
# Then:                 docker build -t omb:"$(dev/release.sh version)" .
# Released images: ghcr.io/tokitaari/omb:<version> (docs/releasing.md).
# The base image is pinned by digest (a multi-platform index), so a build always uses the image that
# was scanned; Dependabot proposes newer digests. Override BASE_IMAGE to use a registry mirror with
# the same digest, e.g.
#   --build-arg BASE_IMAGE=mirror.gcr.io/library/eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
ARG BASE_IMAGE=eclipse-temurin:21-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b

FROM ${BASE_IMAGE} AS extract
WORKDIR /build
COPY target/omb-*.jar app.jar
# Split into layers so dependency layers are cached between releases.
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM ${BASE_IMAGE}
# Security updates that the base image does not have yet (the release scan fails on fixable ones).
RUN apt-get update && apt-get upgrade -y --no-install-recommends && rm -rf /var/lib/apt/lists/*
RUN groupadd --system --gid 10001 omb && useradd --system --uid 10001 --gid omb --no-create-home omb
WORKDIR /app
COPY --from=extract /build/extracted/dependencies/ ./
COPY --from=extract /build/extracted/spring-boot-loader/ ./
COPY --from=extract /build/extracted/snapshot-dependencies/ ./
COPY --from=extract /build/extracted/application/ ./
USER 10001:10001
# 8080: web UI and API; 8081: probes and metrics (management port).
EXPOSE 8080 8081
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
