FROM maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY .mvn ./.mvn
COPY services ./services
COPY shared ./shared
COPY tests/auth-acceptance/pom.xml ./tests/auth-acceptance/pom.xml
COPY db ./db
COPY contracts ./contracts
COPY 需求与技术文档 ./需求与技术文档
ARG SERVICE
RUN --mount=type=cache,id=campus-maven,target=/root/.m2,sharing=locked \
    mvn -B -ntp -pl services/${SERVICE} -am package -DskipTests && cp services/${SERVICE}/target/*-service-*.jar /service.jar

FROM eclipse-temurin:21-jre-jammy@sha256:1eac8b8fee11ca7d6725a48bc5d41992ed1561504ebae25490d2d062847e8269 AS runtime
WORKDIR /app
USER 10001:10001
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/service.jar"]

# CI copies the exact JAR built and tested in this workflow, without Maven/network.
FROM runtime AS prebuilt
ARG SERVICE
COPY --chown=10001:10001 artifacts/services/${SERVICE}/target/*-service-*.jar /app/service.jar

# Default local Compose behavior remains a complete source build.
FROM runtime AS source
COPY --from=build --chown=10001:10001 /service.jar /app/service.jar
