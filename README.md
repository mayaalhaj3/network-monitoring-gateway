# Network Monitoring Gateway

Start with [README-AR.md](README-AR.md).

Java 21+, Maven; framed UTF-8 JSON; one shared protocol/business engine and three TCP transports:
platform threads, virtual threads, Java NIO.

```powershell
mvn clean package
java -jar performance-tests/target/performance-tests.jar self-test
java -jar performance-tests/target/performance-tests.jar benchmark --counts 20,50 --seconds 10 --warmup 3
```

This source bundle was prepared without running its build or runtime tests. No benchmark results are included.

