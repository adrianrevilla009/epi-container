# Needs a finished build: mvn -f backend/pom.xml package
FROM eclipse-temurin:21-jre-alpine
COPY target/epi-control-plane-*-SNAPSHOT.jar /epi.jar
ENTRYPOINT ["java", "-jar", "/epi.jar"]
