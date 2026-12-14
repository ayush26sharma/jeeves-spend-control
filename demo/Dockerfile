FROM eclipse-temurin:21-jdk
ADD https://repo1.maven.org/maven2/org/postgresql/postgresql/42.7.14/postgresql-42.7.14.jar /opt/pgjdbc.jar
COPY Console.java reset.sql /demo/
COPY site /demo/site
EXPOSE 3000
ENTRYPOINT ["java", "-Dsun.net.inetaddr.ttl=0", "-Dsun.net.inetaddr.negative.ttl=0", "-cp", "/opt/pgjdbc.jar", "/demo/Console.java"]
