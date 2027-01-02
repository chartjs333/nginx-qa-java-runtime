FROM eclipse-temurin:25-jdk AS builder
WORKDIR /src
COPY Build.java .
COPY schemas/human-agent-v1.openapi.json schemas/
COPY protocol protocol
COPY git-support git-support
COPY runtime runtime
COPY agent-client agent-client
COPY game-client game-client
RUN java Build.java

FROM eclipse-temurin:25-jre-noble
RUN apt-get update && apt-get install -y --no-install-recommends git libpostgresql-jdbc-java curl \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 10001 --create-home runtime
COPY --from=builder /src/build/runtime.jar /opt/qa/runtime.jar
USER runtime
WORKDIR /home/runtime
ENTRYPOINT ["java","-cp","/opt/qa/runtime.jar:/usr/share/java/postgresql.jar","qa.runtime.Server"]
CMD ["serve","/etc/qa/config.json","/var/lib/qa"]
