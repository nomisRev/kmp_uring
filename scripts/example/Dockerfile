# Two JVMs, and what the scenarios need: Python for the clients, strace to make io_uring_enter fail.
FROM eclipse-temurin:22-jre AS java22
FROM eclipse-temurin:25-jdk-noble
RUN apt-get update && apt-get install -y --no-install-recommends python3 strace && rm -rf /var/lib/apt/lists/*
COPY --from=java22 /opt/java/openjdk /opt/java22
