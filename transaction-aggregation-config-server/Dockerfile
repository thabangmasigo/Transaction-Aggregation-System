# syntax=docker/dockerfile:1

# The build runs on the build machine's own platform (the jar is portable); only the runtime stage is the target's.
FROM --platform=$BUILDPLATFORM eclipse-temurin:25-jdk AS build
WORKDIR /workspace
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q dependency:go-offline
COPY src src
# Tests and style checks run in development and CI; the shared style config (../config) isn't in this build context.
RUN --mount=type=cache,target=/root/.m2 ./mvnw -B -q package -DskipTests -Dcheckstyle.skip -Dspring-javaformat.validate.skip \
    && cp target/*.jar app.jar

FROM eclipse-temurin:25-jre
RUN groupadd --system app && useradd --system --gid app app
WORKDIR /app
COPY --from=build /workspace/app.jar app.jar
USER app
# 8888: configuration, 8889: actuator (health, metrics).
EXPOSE 8888 8889
# The smallest Fargate task (0.5 GB): the serial collector and small thread stacks suit a quiet service.
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-XX:+UseSerialGC", "-Xss512k", "-XX:TieredStopAtLevel=1", "-jar", "app.jar"]
