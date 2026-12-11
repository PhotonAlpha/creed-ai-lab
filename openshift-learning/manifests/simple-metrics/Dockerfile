FROM registry.access.redhat.com/ubi9/openjdk-21-runtime

# Only the jar (built with `mvn -pl creed-simple-metrics -am -DskipTests package`, repackage bound): the build context
# is a temporary directory holding app.jar and this file - docs/ocp-deployment.md §5.
COPY app.jar /deployments/app.jar

# Random UID, GID 0. Profile ocp logs to stdout only (logback-spring.xml), so no log directory is needed.
ENV JAVA_OPTS_APPEND="-XX:MaxRAMPercentage=75"

# 8096 HTTPS (the app's own TLS, Route = passthrough), 8097 actuator, plain HTTP, cluster-internal
EXPOSE 8096 8097
# The base image's run-java.sh starts /deployments/app.jar and reads JAVA_OPTS_APPEND
