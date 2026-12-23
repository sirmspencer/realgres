# realgres

realgres starts real PostgreSQL servers for tests from the JVM. It needs no installed PostgreSQL and no Docker: the server binaries come from the `io.zonky.test.postgres:embedded-postgres-binaries-*` artifact for the current platform.

For an in-memory database that behaves like PostgreSQL without starting a server, see [phogres](https://github.com/sirmspencer/phogres).

## Installation

Maven:

```xml
<dependency>
  <groupId>io.github.sirmspencer</groupId>
  <artifactId>realgres</artifactId>
  <version>VERSION</version>
</dependency>
```

deps.edn:

```clojure
io.github.sirmspencer/realgres {:mvn/version "VERSION"}
```

realgres requires Java 21 or later and a `tar` that can read xz archives.

## Usage

```java
try (Server.Database db = Server.database(List.of("db/schema.sql", "db/seed.sql"))) {
    DataSource ds = db.dataSource();
    String url = db.jdbcUrl();
}
```

`Server.database` starts a server whose `test` database holds what the init files create. The init files run once to build a cluster, which is cached under a key derived from their contents. Each later server starts on a copy of that cluster, so repeated test runs skip the schema load. Each server runs on its own data directory and stops when the database is closed or the JVM exits. Servers left behind by a JVM that exited are cleaned up the next time a server starts.

`Server.launch()` starts a server on an empty cluster, and `Server.createDatabase` adds databases to a running server.

## Binaries

realgres looks for the binaries jar on the classpath and in the local Maven repository, downloads it otherwise, and unpacks it once into the cache.

| Setting | Purpose | Default |
|---|---|---|
| `REALGRES_CACHE` | cache directory for binaries, clusters and running servers | `~/.cache/realgres` |
| `REALGRES_PG_VERSION` or system property `realgres.pg.version` | binaries version, when the classpath has none | `17.12.0` |
| `REALGRES_MAVEN_URL` | Maven repository to download the binaries jar from | Maven Central |

## License

MIT. See [LICENSE](LICENSE).
