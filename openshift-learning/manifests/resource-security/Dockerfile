# creed-resource-security on OpenShift. Build context = a temporary directory holding app.jar and this file only
# (creed-resource/creed-resource-security/docs/ocp-deployment.md §3):
#   mvn -q -pl creed-resource/creed-resource-security -am -DskipTests package   (repackage is bound: executable jar)
FROM registry.access.redhat.com/ubi9/openjdk-21-runtime

COPY app.jar /deployments/app.jar

# Random UID, GID 0: /tmp is always writable, the working dir is not - creed-common-metrics' logback writes its files to
# logging.file.path. OTel export off unless a collector is configured (OTEL_SDK_DISABLED=false + OTEL_EXPORTER_*).
# SPRING_PROFILES_ACTIVE is set by the Deployment, not here: the image stays profile-neutral (dev-token must never be on).
ENV LOGGING_FILE_PATH=/tmp/logs \
    OTEL_SDK_DISABLED=true \
    JAVA_OPTS_APPEND="-XX:MaxRAMPercentage=75"

# plain HTTP: the Route terminates TLS (edge); actuator on the same port, protected by bearer token except health
EXPOSE 18113
# the base image's run-java.sh starts /deployments/app.jar and reads JAVA_OPTS_APPEND
