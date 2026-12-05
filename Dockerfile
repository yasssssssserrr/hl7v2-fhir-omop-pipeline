FROM eclipse-temurin:24-jdk-noble AS build
WORKDIR /src
COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN ./mvnw -B -q dependency:go-offline
COPY src/ src/
# the tests run in CI
RUN ./mvnw -B -q package -DskipTests

FROM eclipse-temurin:24-jre-noble
RUN useradd --system --create-home pipeline
USER pipeline
WORKDIR /home/pipeline
COPY --from=build /src/target/hl7v2-fhir-omop-pipeline-0.1.0.jar app.jar
COPY data/ data/
ENV PIPELINE_DUCKDB_PATH=/home/pipeline/omop.duckdb
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "app.jar"]
