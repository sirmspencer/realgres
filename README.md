# realgres

realgres starts real PostgreSQL servers for tests from the JVM, with no installed PostgreSQL and no Docker. The server binaries come from the [zonky embedded-postgres-binaries](https://github.com/zonkyio/embedded-postgres-binaries) jars (`io.zonky.test.postgres:embedded-postgres-binaries-*`), which package PostgreSQL for each platform.

realgres is a single class with pgjdbc as its only dependency. It caches a cluster with your schema already loaded, so test runs after the first start a server in under a second.

For an in-memory database that behaves like PostgreSQL without starting a server, see [phogres](https://github.com/sirmspencer/phogres).

## Installation

Maven:

```xml
<dependency>
  <groupId>io.github.sirmspencer</groupId>
  <artifactId>realgres</artifactId>
  <version>VERSION</version>
  <scope>test</scope>
</dependency>
```

deps.edn:

```clojure
io.github.sirmspencer/realgres {:mvn/version "VERSION"}
```

This is the only dependency to add. On first use, realgres downloads the binaries jar for the current platform from Maven Central. To pin the binaries or work offline, add the jar for your platform as a test dependency; realgres uses one found on the classpath or in the local Maven repository before downloading.

realgres requires Java 21 or later.

## Usage

```java
try (Server.Database db = Server.database(List.of("db/schema.sql", "db/seed.sql"))) {
    DataSource ds = db.dataSource();
    // run tests against ds, or connect with db.jdbcUrl()
}
```

`Server.database` starts a server on a free localhost port, or on a given one with `Server.database(files, port)`. Its `test` database holds what the init files create. The server stops and its files are removed when the database is closed or the JVM exits.

Init files are plain SQL, including `pg_dump` output with `COPY` blocks. Statements run in order, and an error names the file and line of the failing statement.

### Caching

The first run builds a cluster: it runs `initdb`, loads the init files, and stores the result in the cache under a key derived from the init files' contents and the PostgreSQL version. Every later server, in this JVM or a later one, starts on a copy of that cluster, so `initdb` and the schema load are skipped. Where the file system supports it (APFS on macOS, Btrfs or XFS on Linux), the copy is a copy-on-write clone and costs almost nothing.

Changing an init file changes the key, so the next run builds a new cluster. The cache keeps the three most recent clusters.

Servers left behind by a JVM that was killed are stopped and removed the next time any JVM starts a server.

### A database per test

`createDatabase` copies the `test` database into a new database on the same server, which gives each test its own data without starting another server:

```java
Server.createDatabase(db.instance(), "order_test");
String url = "jdbc:postgresql://localhost:" + db.port() + "/order_test?user=postgres";
```

PostgreSQL copies a database only while nothing is connected to it, so close connections to `test` first.

`Server.launch()` starts a server on an empty cluster instead.

### A fixed port

Pass a port when something outside the JVM, such as a tool or a config file, expects the server at a known address:

```java
try (Server.Database db = Server.database(List.of("db/schema.sql"), 54321)) {
    // jdbc:postgresql://localhost:54321/test?user=postgres
}
```

A port of `0` picks a free one, which is the default. A requested port that is already in use fails at once with an `IllegalStateException`, rather than moving to another port. `Server.launch(files, port)` takes a port the same way.

### Server settings

The server is tuned for throwaway data: `fsync`, `synchronous_commit` and `full_page_writes` are off. A crash can lose data, which does not matter for a test database and makes writes faster.

## Configuration

| Setting | Purpose | Default |
|---|---|---|
| `REALGRES_CACHE` | cache directory for binaries, clusters and running servers | `~/.cache/realgres` |
| `REALGRES_PG_VERSION` or system property `realgres.pg.version` | binaries version, when the classpath has none | `17.12.0` |
| `REALGRES_MAVEN_URL` | Maven repository to download the binaries jar from | Maven Central |

## Platforms

| Platform | Binaries |
|---|---|
| macOS, Apple silicon and Intel | `darwin-arm64v8`, `darwin-amd64` |
| Linux, x86_64 and arm64 | `linux-amd64`, `linux-arm64v8` |
| Alpine Linux | `linux-amd64-alpine`, `linux-arm64v8-alpine` |
| Windows, x86_64 | `windows-amd64` |

The binaries are unpacked with the system `tar`, which must read xz archives. Linux needs the `en_US.UTF-8` locale, so that text sorts as it does on a typical server.

Windows support has not yet been tested.

## Comparison with zonky embedded-postgres

[zonky embedded-postgres](https://github.com/zonkyio/embedded-postgres) uses the same binaries. The differences that matter:

| | zonky embedded-postgres | realgres |
|---|---|---|
| Startup | runs `initdb` on every start | starts on a cached cluster |
| Schema | the preparer runs again in every JVM | loaded once per change to the init files |
| Schema sources | SQL, Flyway, Liquibase | SQL files |
| Test framework support | JUnit 4 rules, JUnit 5 extensions, Spring through `embedded-database-spring-test` | none; plain Java API |
| Server settings | `synchronous_commit` off | `fsync`, `synchronous_commit` and `full_page_writes` off |
| Dependencies | commons-io, commons-lang3, commons-compress, commons-codec, xz, slf4j | pgjdbc |
| Cleanup after a killed JVM | none; servers stop from a shutdown hook only | the next run stops and removes them |

Benchmark: a schema of 40 tables, each with two indexes, a view and 1,000 rows. Both libraries ran PostgreSQL 17.12 on an Apple M4 Pro. Times are medians of five runs (three for realgres's first run), in milliseconds.

| | Startup with schema loaded | New database per test | Workload |
|---|---|---|---|
| zonky embedded-postgres 2.2.3 | 2,509 | 611 | 628 |
| realgres, first run | 2,923 | 295 | 376 |
| realgres, later runs | 789 | 224 | 373 |

The workload is 5,000 single-row inserts in autocommit, 500 indexed lookups, and an update of 1,000 rows.

## License

MIT. See [LICENSE](LICENSE).
