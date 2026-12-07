# Runtime image for the Spring Boot services (gallery-service, gateway, notification-worker).
# The jar is built by Maven BEFORE docker build (./mvnw -B -DskipTests package, or by `mvn verify` in CI), so the
# image contains exactly the artifact the tests ran against; Docker does not re-run the build.
#
#   docker build -f deploy/docker/Dockerfile --build-arg MODULE=gallery-service -t photo-gallery/gallery-service:dev .
#
# Spring Boot's layertools split the fat jar so rarely changing dependency layers are cached between rebuilds.
ARG JRE_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble

FROM ${JRE_IMAGE} AS extract
ARG MODULE
WORKDIR /build
COPY ${MODULE}/target/${MODULE}-0.1.0-SNAPSHOT.jar app.jar
RUN java -Djarmode=tools -jar app.jar extract --layers --launcher --destination extracted

FROM ${JRE_IMAGE}
ARG MODULE
LABEL org.opencontainers.image.title="photo-gallery ${MODULE}" \
      org.opencontainers.image.source="local build"
# Fixed non-root uid/gid so Kubernetes can enforce runAsNonRoot without a name lookup.
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY --from=extract /build/extracted/dependencies/ ./
COPY --from=extract /build/extracted/spring-boot-loader/ ./
COPY --from=extract /build/extracted/snapshot-dependencies/ ./
COPY --from=extract /build/extracted/application/ ./
USER 10001:10001
# Heap = 60% of the container memory limit (not the node's RAM), leaving ~40% for metaspace, thread stacks, code
# cache and Netty/NIO direct buffers so the pod is not OOM-killed. Fail fast on OOM so Kubernetes restarts the pod
# instead of a half-alive JVM.
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError"
# exec-form ENTRYPOINT: java is PID 1 and receives SIGTERM directly, so Spring's graceful shutdown runs.
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
