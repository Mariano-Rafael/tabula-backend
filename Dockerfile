# syntax=docker/dockerfile:1
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app
COPY .mvn .mvn
COPY mvnw pom.xml ./
RUN chmod +x mvnw && ./mvnw -B dependency:go-offline
COPY src src
RUN ./mvnw -B package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN useradd --create-home --shell /bin/bash tabula
COPY --from=build /app/target/*.jar app.jar
RUN mkdir -p /app/models && chown -R tabula:tabula /app
USER tabula
EXPOSE 8080
ENV RUNTIME_NLU_PROVIDER=onnx
ENV RUNTIME_NLU_ONNX_MODEL_DIR=/app/models/paraphrase-multilingual-MiniLM-L12-v2
ENTRYPOINT ["java", "-Djava.net.preferIPv4Stack=true", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
