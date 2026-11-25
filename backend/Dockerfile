FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /source
COPY pom.xml .
RUN mvn -B dependency:go-offline
COPY src src
RUN mvn -B package -DskipTests

FROM docker:29-cli AS docker-cli

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=docker-cli /usr/local/bin/docker /usr/local/bin/docker
COPY --from=build /source/target/gamecloud-0.1.0.jar /app/gamecloud.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/gamecloud.jar"]
