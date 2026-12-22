FROM maven:3.9-eclipse-temurin-21 AS builder
WORKDIR /app
COPY pom.xml .
COPY src ./src
COPY lib ./lib
RUN mvn -B package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=builder /app/target/DBRepro-1.0.0.jar /app/target/DBRepro-1.0.0.jar
COPY lib /app/lib
COPY conf /app/conf
COPY benchmarks /app/benchmarks
ENTRYPOINT ["java", "-jar", "/app/target/DBRepro-1.0.0.jar"]
CMD ["--help"]
