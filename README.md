# HYTE Platform #

## Modular services Runtime ##

HYTE Platform provides a standards-based runtime for running modular applications. Support for using REST APIs, enterprise messaging and integration flows.

## Components ##

 * Java 25 (runtime and build; bytecode targets Java 17)
 * Jakarta EE APIs (upstream jakarta.* API jars: JMS 3.1, Servlet 6.1, RESTful Web Services 4.0, XML Binding 4.0)
 * Apache ActiveMQ (v6.4.0) for messaging and eventing
 * Apache Camel (v4.23.0) for integration and low-code process flows
 * Apache CXF (v4.2.5) for REST APIs (Jakarta RESTful Web Services), wired with OSGi Declarative Services
 * Apache Karaf (v4.5.0) lightweight runtime, with Eclipse Jetty (v12.1.16) on Pax Web (v11.1.4)
 * Spring Framework (v7.0.12) for ActiveMQ XML configuration and camel-jms
 * Jackson (v2.23.1) for JSON data formats
 * H2 Database (v2.5.252) in HYTE DB
 * LMAX disruptor (v3.4.4) for high-speed async logging with log4j2

Latest version: 4.4.8.hyte-26100

### Default admin account and ports ###

Default administrator account name: admin
Default password: admin

| **Service** | **Port** | **URL** | **Example usage** |
|---------|------|-----|---------|
| HTTP    | 8181 | http://localhost:8181 | wget http://localhost:8181 |
| API base url | 8181 | http://localhost:8181/api | wget http://localhost:8181/api |
| SSH     | 8101 | ssh://localhost:8101 | ssh -p 8101 admin@localhost |
| JMXMP   | 9999 | service:jmx:jmxmp://localhost:9999 | |
| JMX     | 44444/1099 | service:jmx:rmi://localhost:44444/jndi/rmi://localhost:1099/karaf-root | |

## Downloads:
 * UNIX 64-bit tar.gz: [Download latest](https://repo1.maven.org/maven2/io/hyte/platform/hyte-runtime/4.4.8.hyte-26100/hyte-runtime-4.4.8.hyte-26100-unix.tar.gz)
 * Windows 64-bit zip: [Download latest](https://repo1.maven.org/maven2/io/hyte/platform/hyte-runtime/4.4.8.hyte-26100/hyte-runtime-4.4.8.hyte-26100-win64.zip)

### Maven coordinates for UNIX: ###
```
<dependency>
    <groupId>io.hyte.platform</groupId>
    <artifactId>hyte-runtime</artifactId>
    <version>4.4.8.hyte-26100</version>
    <classifier>unix</classifier>
    <type>tar.gz</type>
</dependency>
```

### Maven coordinates for Windows: ###
```
<dependency>
    <groupId>io.hyte.platform</groupId>
    <artifactId>hyte-runtime</artifactId>
    <version>4.4.8.hyte-26100</version>
    <classifier>win64</classififer>
    <type>zip</type>
</dependency>
```

## HYTE MQ ##

HYTE MQ is a packaged build of Apache ActiveMQ that applies enterprise grade best practices

## Downloads:
 * UNIX 64-bit tar.gz: [Download latest](https://repo1.maven.org/maven2/io/hyte/platform/hyte-mq/4.4.8.hyte-26100/hyte-mq-4.4.8.hyte-26100-unix.tar.gz)
 * Windows 64-bit zip: [Download latest](https://repo1.maven.org/maven2/io/hyte/platform/hyte-mq/4.4.8.hyte-26100/hyte-mq-4.4.8.hyte-26100-win64.zip)

### Maven coordinates for UNIX: ###
```
<dependency>
    <groupId>io.hyte.platform</groupId>
    <artifactId>hyte-mq</artifactId>
    <version>4.4.8.hyte-26100</version>
    <classifier>unix</classifier>
    <type>tar.gz</type>
</dependency>
```

### Maven coordinates for Windows: ###
```
<dependency>
    <groupId>io.hyte.platform</groupId>
    <artifactId>hyte-mq</artifactId>
    <version>4.4.8.hyte-26100</version>
    <classifier>win64</classififer>
    <type>zip</type>
</dependency>
```

## HYTE DB ##

HYTE DB is a packaged build of H2 Database

### Downloads:
 * UNIX 64-bit tar.gz: [Download latest](https://repo1.maven.org/maven2/io/hyte/platform/hyte-db/4.4.8.hyte-26100/hyte-db-4.4.8.hyte-26100-unix.tar.gz)
 * Windows 64-bit zip: [Download latest](https://repo1.maven.org/maven2/io/hyte/platform/hyte-db/4.4.8.hyte-26100/hyte-db-4.4.8.hyte-26100-win64.zip)

### Maven coordinates for UNIX: ###
```
<dependency>
    <groupId>io.hyte.platform</groupId>
    <artifactId>hyte-db</artifactId>
    <version>4.4.8.hyte-26100</version>
    <classifier>unix</classifier>
    <type>tar.gz</type>
</dependency>
```

### Maven coordinates for Windows: ###
```
<dependency>
    <groupId>io.hyte.platform</groupId>
    <artifactId>hyte-db</artifactId>
    <version>4.4.8.hyte-26100</version>
    <classifier>win64</classififer>
    <type>zip</type>
</dependency>
```

[![Codacy Badge](https://api.codacy.com/project/badge/Grade/32c2b2ab5c3e4646bda106ee65e9a6d1)](https://www.codacy.com/app/mattrpav_2/runtime?utm_source=github.com&amp;utm_medium=referral&amp;utm_content=hyteio/runtime&amp;utm_campaign=Badge_Grade)
