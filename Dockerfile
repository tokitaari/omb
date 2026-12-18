# Runtime image for Open Message Bridge: a Java runtime made smaller with jlink, on a distroless base
# (no shell, no package manager). It runs as a non-root user.
# Build the jar first:  mvn package -DskipTests
# Then:                 docker build -t omb:"$(dev/release.sh version)" .
# Released images: ghcr.io/tokitaari/omb:<version> (docs/releasing.md).
#
# The two base images are pinned by digest (multi-platform indexes). Thus a build always uses the
# scanned images. To use a registry mirror, give the same digest. Example:
#   --build-arg JDK_IMAGE=mirror.gcr.io/library/eclipse-temurin:21-jdk@sha256:<digest below>
ARG JDK_IMAGE=eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d
ARG RUNTIME_IMAGE=gcr.io/distroless/base-nossl-debian13:nonroot@sha256:a6d287ece9070d33e24682f426e24c95f3ee30ca5a5ffc0826d6be87aba0441b

FROM ${JDK_IMAGE} AS build
# Modules of the Java runtime: the modules that jdeps finds in the jar, and the modules that the JVM
# loads by name at runtime. These are jdk.charsets for IBM MQ code pages, jdk.crypto.ec for
# elliptic-curve TLS, Kerberos, DNS and locales.
# ImageJavaModulesIT (T-176) fails when a dependency needs a module that is missing here.
ARG JAVA_MODULES=java.base,java.compiler,java.desktop,java.instrument,java.management,java.naming,java.net.http,java.prefs,java.rmi,java.scripting,java.security.jgss,java.security.sasl,java.sql,java.sql.rowset,java.xml,java.xml.crypto,jdk.charsets,jdk.crypto.ec,jdk.httpserver,jdk.jfr,jdk.localedata,jdk.management,jdk.naming.dns,jdk.net,jdk.security.auth,jdk.security.jgss,jdk.unsupported,jdk.zipfs
RUN jlink --add-modules "${JAVA_MODULES}" --include-locales=en,de \
      --strip-debug --no-man-pages --no-header-files --compress=zip-6 --output /jre
WORKDIR /build
COPY target/omb-*.jar app.jar
# Split into layers so dependency layers are cached between releases.
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM ${RUNTIME_IMAGE}
ENV JAVA_HOME=/opt/java \
    PATH=/opt/java/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
COPY --from=build /jre /opt/java
WORKDIR /app
COPY --from=build /build/extracted/dependencies/ ./
COPY --from=build /build/extracted/spring-boot-loader/ ./
COPY --from=build /build/extracted/snapshot-dependencies/ ./
COPY --from=build /build/extracted/application/ ./
# The project's license; the base image keeps its own license files in /usr/share/doc and the Java
# runtime its notices in /opt/java/legal.
COPY LICENSE NOTICE /licenses/
LABEL org.opencontainers.image.licenses="Apache-2.0"
# The distroless user "nonroot". Files belong to root and are world-readable, so any user ID works,
# including the random one OpenShift assigns.
USER 65532:65532
# 8080: web UI and API; 8081: probes and metrics (management port).
EXPOSE 8080 8081
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
