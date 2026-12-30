# Stage 1: build and test the C++ engine
FROM debian:bookworm-slim AS engine
RUN apt-get update && apt-get install -y --no-install-recommends g++ make && rm -rf /var/lib/apt/lists/*
WORKDIR /src/engine
COPY engine/ .
RUN make all && make test SAN=

# Stage 2: build the Java server
FROM eclipse-temurin:21-jdk AS server
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
WORKDIR /src/server
COPY server/ .
RUN ./build.sh

# Stage 3: runtime
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=engine /src/engine/build/bourse-engine /app/bin/bourse-engine
COPY --from=server /src/server/bourse.jar /app/bourse.jar
COPY --from=server /src/server/lib /app/lib
COPY server/web /app/web
COPY sql /app/sql
ENV PORT=8080 \
    BOURSE_DB=/app/data/bourse.db \
    BOURSE_SQL=/app/sql \
    BOURSE_WEB=/app/web \
    BOURSE_ENGINE=/app/bin/bourse-engine
RUN useradd --system --uid 10001 --home /app bourse && mkdir -p /app/data && chown -R bourse /app/data
USER bourse
EXPOSE 8080
CMD ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/bourse.jar"]
