# syntax=docker/dockerfile:1

# The build runs on the build machine's own platform (the jar is portable); only the runtime stage is the target's.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk AS build
# Node (installed by the Maven build for the UI) needs libatomic, which the image doesn't have.
RUN apt-get update && apt-get install -y --no-install-recommends libatomic1 && rm -rf /var/lib/apt/lists/*
WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
# The UI is built into the jar by the Maven build (frontend-maven-plugin installs its own Node).
COPY ui ui
COPY src src
# Tests and style checks run in development and CI; the shared style config (../config) isn't in this build context.
RUN --mount=type=cache,target=/root/.m2 --mount=type=cache,target=/root/.npm \
    ./mvnw -B -q package -DskipTests -Dcheckstyle.skip -Dspring-javaformat.validate.skip \
    && cp target/*.jar app.jar

FROM eclipse-temurin:25-jre
RUN groupadd --system app && useradd --system --gid app app
WORKDIR /app
COPY --from=build /workspace/app.jar app.jar
USER app
# 8000: UI and APIs, 8001: actuator (health, metrics), kept off the public port.
EXPOSE 8000 8001
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "app.jar"]
