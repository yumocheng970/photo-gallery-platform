# LOCAL runner image for image-lambda: runs the real handler class through LocalRunner in a plain JVM, used as a
# Kubernetes Job in kind. This is NOT an AWS Lambda container image (no Lambda Runtime Interface Client) and it is
# not what Phase 7 would deploy; AWS Lambda takes the same shaded jar as a zip/jar deployment package.
#
#   docker build -f deploy/docker/image-lambda.Dockerfile -t photo-gallery/image-lambda:dev .
#   docker run --rm --env-file ... photo-gallery/image-lambda:dev --key originals/<album>/<photo>/<upload>/source
ARG JRE_IMAGE=eclipse-temurin:21.0.13.1_2-jre-noble
FROM ${JRE_IMAGE}
LABEL org.opencontainers.image.title="photo-gallery image-lambda local runner"
RUN groupadd --system --gid 10001 app && useradd --system --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY image-lambda/target/image-lambda-0.1.0-SNAPSHOT.jar image-lambda.jar
USER 10001:10001
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:+ExitOnOutOfMemoryError -Djava.awt.headless=true"
ENTRYPOINT ["java", "-cp", "/app/image-lambda.jar", "com.photogallery.imagelambda.local.LocalRunner"]
