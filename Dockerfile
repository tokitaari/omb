# Runtime image for Open Message Bridge.
# Build the jar first:  mvn package -DskipTests
# Then:                 docker build -t omb:0.1.0-SNAPSHOT .
# Override BASE_IMAGE to use a registry mirror, e.g. mirror.gcr.io/library/eclipse-temurin:21-jre
ARG BASE_IMAGE=eclipse-temurin:21-jre

FROM ${BASE_IMAGE} AS extract
WORKDIR /build
COPY target/omb-*.jar app.jar
# Split into layers so dependency layers are cached between releases.
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM ${BASE_IMAGE}
RUN groupadd --system --gid 10001 omb && useradd --system --uid 10001 --gid omb --no-create-home omb
WORKDIR /app
COPY --from=extract /build/extracted/dependencies/ ./
COPY --from=extract /build/extracted/spring-boot-loader/ ./
COPY --from=extract /build/extracted/snapshot-dependencies/ ./
COPY --from=extract /build/extracted/application/ ./
USER 10001:10001
EXPOSE 8080
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
