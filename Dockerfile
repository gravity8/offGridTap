# One Dockerfile for both backend services, chosen with --build-arg MODULE=platform|mock-partner.
#
#   1. build    — compile the Spring Boot fat jar from source with Gradle (tests run in CI, not here:
#                 the platform's integration tests need Testcontainers).
#   2. extract  — split the jar into Spring Boot layers, so a code change only rebuilds the small
#                 `application` layer and the dependency layers stay cached.
#   3. runtime  — a JRE only, non-root user, layers copied least- to most-changing.
#
# Secrets never enter the image (.dockerignore excludes them); issuer keys are created at first
# start on a mounted volume.

ARG MODULE=platform

# ---- 1. build ----
FROM gradle:8.14.3-jdk21 AS build
ARG MODULE
WORKDIR /src
# Build files first so dependency resolution is cached between source-only changes.
COPY settings.gradle.kts build.gradle.kts ./
COPY protocol/build.gradle.kts protocol/
COPY phone-core/build.gradle.kts phone-core/
COPY simulator/build.gradle.kts simulator/
COPY platform/build.gradle.kts platform/
COPY mock-partner/build.gradle.kts mock-partner/
RUN gradle --no-daemon -q :${MODULE}:dependencies > /dev/null || true
COPY . .
RUN gradle --no-daemon -q :${MODULE}:bootJar -x test \
 && cp ${MODULE}/build/libs/${MODULE}.jar /src/application.jar

# ---- 2. extract layers ----
FROM eclipse-temurin:24-jre AS extract
WORKDIR /extract
COPY --from=build /src/application.jar application.jar
RUN java -Djarmode=tools -jar application.jar extract --layers --destination layers

# ---- 3. runtime ----
FROM eclipse-temurin:24-jre
RUN groupadd --system app && useradd --system --gid app --home /app app \
 && mkdir -p /app /data/secrets && chown -R app:app /app /data
WORKDIR /app
COPY --from=extract --chown=app:app /extract/layers/dependencies/ ./
COPY --from=extract --chown=app:app /extract/layers/spring-boot-loader/ ./
COPY --from=extract --chown=app:app /extract/layers/snapshot-dependencies/ ./
COPY --from=extract --chown=app:app /extract/layers/application/ ./
USER app
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75"
ENTRYPOINT ["java", "-jar", "application.jar"]
