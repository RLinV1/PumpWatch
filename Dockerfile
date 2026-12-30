# Build one app image: docker build --build-arg MODULE=connectors|replay|pipeline|api .
FROM maven:3.9.16-eclipse-temurin-21@sha256:99e61abcff91a9b1333463bd8451fb18495d6eba9250ac66a338b518f8278320 AS build
ARG MODULE
WORKDIR /src
# poms first so the dependency layer is cached until a pom changes
COPY pom.xml .
COPY common/pom.xml common/
COPY connectors/pom.xml connectors/
COPY replay/pom.xml replay/
COPY pipeline/pom.xml pipeline/
COPY api/pom.xml api/
RUN mvn -B -q dependency:go-offline || true
COPY common common
COPY connectors connectors
COPY replay replay
COPY pipeline pipeline
COPY api api
RUN mvn -B -q -pl ${MODULE} -am package -DskipTests

FROM eclipse-temurin:21.0.13.1_2-jre@sha256:29a28010cbba870b62ada5c495c258393aef8476c9ba886059de4901024bbd6b
ARG MODULE
ARG PORT=8080
RUN useradd --system --uid 10001 --no-create-home app
WORKDIR /app
COPY --from=build /src/${MODULE}/target/*.jar app.jar
USER app
EXPOSE ${PORT}
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
