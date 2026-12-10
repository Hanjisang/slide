FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
RUN mvn -q -DskipTests dependency:go-offline
COPY src src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
COPY --from=build /workspace/target/medical-report-platform-0.5.0.jar app.jar
RUN mkdir -p /data/reports /data/slides /data/slide-ingress /data/storage-archive /data/storage-backup \
    && printf ARCHIVE > /data/storage-archive/.medreport-storage \
    && printf BACKUP > /data/storage-backup/.medreport-storage
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
