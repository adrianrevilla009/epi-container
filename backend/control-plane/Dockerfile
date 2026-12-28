# Needs a finished build: mvn -f backend/pom.xml package
FROM eclipse-temurin:21-jre-alpine
COPY target/epi-control-plane-*-SNAPSHOT.jar /epi.jar
# The image's own entrypoint adds what is in /certificates to the authorities that Java trusts.
ENTRYPOINT ["sh", "-c", "if [ -s /epi-home/extra-ca.pem ]; then mkdir -p /certificates && cp /epi-home/extra-ca.pem /certificates/extra.crt && export USE_SYSTEM_CA_CERTS=1; fi; exec /__cacert_entrypoint.sh java -jar /epi.jar"]
