package io.github.sirmspencer.realgres;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/** real postgres servers for tests. the binaries come from a postgres-binaries jar
 *  (io.zonky.test.postgres/embedded-postgres-binaries-*) for this platform only, found on the
 *  classpath or in the local maven repository or else downloaded, and unpacked once into the
 *  cache. each server runs on its own data directory under the cache's run/ directory, owned
 *  by the JVM that started it; a later JVM stops and removes servers whose owner is gone */
public final class Server {
    private Server() {}

    /** REALGRES_CACHE, or ~/.cache/realgres */
    static Path cacheRoot() {
        String env = System.getenv("REALGRES_CACHE");
        return env != null && !env.isBlank() ? Path.of(env) : Path.of(System.getProperty("user.home"), ".cache", "realgres");
    }

    // binaries

    private static String os() {
        String n = System.getProperty("os.name").toLowerCase(Locale.ROOT);
        if (n.contains("mac")) return "darwin";
        if (n.contains("win")) return "windows";
        return "linux";
    }

    private static boolean windows() { return os().equals("windows"); }

    private static String arch() {
        String a = System.getProperty("os.arch").toLowerCase(Locale.ROOT);
        if (a.equals("aarch64") || a.equals("arm64")) return "arm_64";
        if (a.equals("amd64") || a.equals("x86_64")) return "x86_64";
        return a;
    }

    /** the zonky binaries version used unless the classpath has one: REALGRES_PG_VERSION,
     *  system property realgres.pg.version, or this default */
    static final String DEFAULT_VERSION = "17.12.0";

    static String version() {
        String v = System.getenv("REALGRES_PG_VERSION");
        if (v == null || v.isBlank()) v = System.getProperty("realgres.pg.version");
        return v == null || v.isBlank() ? DEFAULT_VERSION : v;
    }

    private static boolean alpine() { return os().equals("linux") && Files.exists(Path.of("/etc/alpine-release")); }

    /** the archive's name inside the binaries jar */
    private static String archiveName() {
        return "postgres-" + os() + "-" + arch() + (alpine() ? "-alpine_linux" : "") + ".txz";
    }

    /** the binaries jar's artifact for this platform, as zonky names it */
    private static String artifact() {
        String a = switch (arch()) {
            case "arm_64" -> "arm64v8";
            case "x86_64" -> "amd64";
            default -> throw new IllegalStateException("no postgres binaries for architecture " + arch());
        };
        return "embedded-postgres-binaries-" + os() + "-" + a + (alpine() ? "-alpine" : "");
    }

    private static final String GROUP_PATH = "io/zonky/test/postgres/";

    private static Path localRepo() {
        String r = System.getProperty("maven.repo.local");
        return r != null && !r.isBlank() ? Path.of(r) : Path.of(System.getProperty("user.home"), ".m2", "repository");
    }

    /** REALGRES_MAVEN_URL, or maven central */
    private static String remoteRepo() {
        String r = System.getenv("REALGRES_MAVEN_URL");
        r = r != null && !r.isBlank() ? r : "https://repo1.maven.org/maven2";
        return r.endsWith("/") ? r : r + "/";
    }

    private static Path binaries;

    /** the unpacked binaries' directory, holding bin/, lib/ and share/. the archive comes from a
     *  binaries jar on the classpath if there is one, else from the jar for version() in the local
     *  maven repository, downloaded there first if it is missing */
    public static synchronized Path binaries() {
        if (binaries != null) return binaries;
        URL url = Server.class.getClassLoader().getResource(archiveName());
        // a classpath resource's url names its jar, and the jar its version
        String key = url != null ? sha256(url.toString()).substring(0, 16) : version() + "-" + artifact();
        Path dir = cacheRoot().resolve("bin").resolve(key);
        if (!Files.exists(dir.resolve("bin/postgres"))) {
            withLock(cacheRoot().resolve("bin.lock"), () -> {
                if (Files.exists(dir.resolve("bin/postgres"))) return;
                if (url != null) {
                    try (InputStream in = url.openStream()) { unpack(in, dir); }
                } else {
                    try (java.util.zip.ZipFile jar = new java.util.zip.ZipFile(localJar().toFile())) {
                        java.util.zip.ZipEntry e = jar.getEntry(archiveName());
                        if (e == null) throw new IllegalStateException(jar.getName() + " holds no " + archiveName());
                        try (InputStream in = jar.getInputStream(e)) { unpack(in, dir); }
                    }
                }
            });
        }
        binaries = dir;
        return dir;
    }

    /** the binaries jar for version() in the local maven repository, downloaded if missing */
    private static Path localJar() throws IOException, InterruptedException {
        String rel = GROUP_PATH + artifact() + "/" + version() + "/" + artifact() + "-" + version() + ".jar";
        Path jar = localRepo().resolve(rel);
        if (Files.exists(jar)) return jar;
        String url = remoteRepo() + rel;
        java.net.http.HttpClient http = java.net.http.HttpClient.newBuilder()
            .followRedirects(java.net.http.HttpClient.Redirect.NORMAL).connectTimeout(java.time.Duration.ofSeconds(20)).build();
        Files.createDirectories(cacheRoot());
        Path tmp = Files.createTempFile(cacheRoot(), "download", ".tmp");
        try {
            var res = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofFile(tmp));
            if (res.statusCode() != 200) throw new IOException("HTTP " + res.statusCode());
            var sum = http.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(url + ".sha1")).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
            if (sum.statusCode() != 200) throw new IOException("HTTP " + sum.statusCode() + " for " + url + ".sha1");
            String expected = sum.body().trim().split("\\s+")[0];
            String actual = digest("SHA-1", Files.readAllBytes(tmp));
            if (!actual.equalsIgnoreCase(expected)) throw new IOException("checksum mismatch: " + actual + " is not " + expected);
            Files.createDirectories(jar.getParent());
            Files.move(tmp, jar, StandardCopyOption.REPLACE_EXISTING);
            return jar;
        } catch (IOException e) {
            throw new IllegalStateException("could not download postgres binaries from " + url + ": " + e.getMessage()
                + "\nput that jar at " + jar + ", set REALGRES_MAVEN_URL to a reachable maven repository,"
                + " or set REALGRES_PG_VERSION to a version you have");
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** unpacks an xz tar archive into dir, by way of a temporary directory beside it */
    private static void unpack(InputStream archive, Path dir) throws IOException, InterruptedException {
        Files.createDirectories(dir.getParent());
        Path tmp = Files.createTempDirectory(dir.getParent(), "unpack");
        ProcessBuilder pb = new ProcessBuilder("tar", "-xJf", "-", "-C", tmp.toString());
        Path err = tmp.resolve("tar.err");
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(err.toFile());
        Process p = pb.start();
        try (OutputStream out = p.getOutputStream()) { archive.transferTo(out); }
        if (!waitFor(p, 300)) {
            String msg = Files.readString(err);
            deleteTree(tmp);
            throw new IllegalStateException("unpacking postgres failed: " + msg);
        }
        Files.delete(err);
        Files.move(tmp, dir, StandardCopyOption.ATOMIC_MOVE);
    }

    // processes

    private interface IoAction { void run() throws IOException, InterruptedException; }

    /** runs action holding an exclusive lock on file, across JVMs */
    static void withLock(Path file, IoAction action) {
        try {
            Files.createDirectories(file.getParent());
            try (FileChannel ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = ch.lock()) {
                action.run();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static boolean waitFor(Process p, int seconds) throws InterruptedException {
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) { p.destroyForcibly(); return false; }
        return p.exitValue() == 0;
    }

    /** runs a command to completion, its output in log; throws with the log when it fails */
    private static void run(Path log, String... cmd) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        if (!waitFor(p, 120)) throw new IllegalStateException(String.join(" ", cmd) + " failed:\n" + Files.readString(log));
    }

    private static String bin(String tool) { return binaries().resolve("bin").resolve(tool + (windows() ? ".exe" : "")).toString(); }

    /** a new cluster in data, owned by role postgres without a password */
    static void initdb(Path data) {
        try {
            Path log = Files.createTempFile("initdb", ".log");
            try {
                // en_US.UTF-8 sorts text like a typical server. without it text would sort differently
                // than in production, so a missing locale is an error rather than a fallback. windows
                // names the same locale en-US
                try {
                    run(log, bin("initdb"), "-D", data.toString(), "-U", "postgres", "-A", "trust", "-E", "UTF8",
                        windows() ? "--locale=en-US" : "--locale=en_US.UTF-8", "--no-sync");
                } catch (IllegalStateException e) {
                    deleteTree(data);
                    throw new IllegalStateException(e.getMessage() + "\ninitdb failed; if the output above names the locale, "
                        + "this machine lacks en_US.UTF-8. install it, e.g. on debian or ubuntu: "
                        + "apt-get install -y locales && locale-gen en_US.UTF-8; on rhel or fedora: dnf install -y glibc-langpack-en");
                }
            } finally {
                Files.deleteIfExists(log);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    /** whether port can be bound on localhost, where postgres listens */
    private static boolean portFree(int port) {
        try (ServerSocket s = new ServerSocket(port, 1, java.net.InetAddress.getLoopbackAddress())) {
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** a running server */
    public static final class Instance {
        public final Path data;
        public final int port;
        public final ProcessHandle process;
        private final Thread hook;

        Instance(Path data, int port, ProcessHandle process) {
            this.data = data;
            this.port = port;
            this.process = process;
            this.hook = new Thread(this::stopNow, "realgres server stop");
        }

        /** stops the server and removes its run directory */
        public void stop() {
            stopNow();
            try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException e) { /* shutting down */ }
        }

        private synchronized void stopNow() {
            if (!process.isAlive() && !Files.exists(data.getParent())) return;
            stopServer(data, process);
            deleteTree(data.getParent());
        }
    }

    /** stops the server on data: an immediate shutdown, since the data is thrown away */
    private static void stopServer(Path data, ProcessHandle postmaster) { stopServer(data, postmaster, "immediate"); }

    private static void stopServer(Path data, ProcessHandle postmaster, String mode) {
        if (postmaster.isAlive()) {
            try {
                Path log = Files.createTempFile("pg_ctl", ".log");
                try { run(log, bin("pg_ctl"), "-D", data.toString(), "stop", "-m", mode, "-w"); }
                catch (IllegalStateException e) { /* forced below */ }
                finally { Files.deleteIfExists(log); }
            } catch (IOException e) {
                /* forced below */
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (postmaster.isAlive()) postmaster.destroyForcibly();
    }

    private static final AtomicInteger RUNS = new AtomicInteger();

    /** a server of its own holding what the init files create, for a test run to connect to */
    public static final class Database implements AutoCloseable {
        private final Instance instance;
        private final PGSimpleDataSource dataSource;

        Database(Instance instance) {
            this.instance = instance;
            this.dataSource = new PGSimpleDataSource();
            dataSource.setURL(jdbcUrl());
        }

        public DataSource dataSource() { return dataSource; }
        public String jdbcUrl() { return "jdbc:postgresql://localhost:" + instance.port + "/" + DATABASE + "?user=postgres"; }
        public String databaseName() { return DATABASE; }
        public int port() { return instance.port; }
        public Instance instance() { return instance; }

        /** stops the server and removes its files */
        @Override public void close() { instance.stop(); }
    }

    /** starts a server on a copy of the cluster for init. paths are Path, File or String */
    public static Database database(List<?> init) { return database(init, 0); }

    /** like database(init), on port of localhost; 0 picks a free port */
    public static Database database(List<?> init, int port) {
        List<Path> paths = new ArrayList<>();
        for (Object o : init) {
            if (o instanceof Path p) paths.add(p);
            else if (o instanceof java.io.File f) paths.add(f.toPath());
            else if (o instanceof String str) paths.add(Path.of(str));
            else throw new IllegalArgumentException("not a path: " + o);
        }
        return new Database(launch(paths, port));
    }

    /** starts a server on a fresh cluster with an empty database */
    public static Instance launch() { return launch(List.of()); }

    /** starts a server on a copy of the cluster for init, whose database holds what
     *  the init files create. the server stops when the JVM exits, or on stop() */
    public static Instance launch(List<Path> init) { return launch(init, 0); }

    /** like launch(init), on port of localhost; 0 picks a free port */
    public static Instance launch(List<Path> init, int port) {
        if (port < 0 || port > 65535) throw new IllegalArgumentException("port must be 0 to 65535: " + port);
        // before copying the cluster, which on windows takes seconds
        if (port != 0 && !portFree(port)) throw new IllegalStateException("port " + port + " is in use");
        cleanStale();
        try {
            Path runs = cacheRoot().resolve("run");
            Files.createDirectories(runs);
            Path run = Files.createDirectory(runs.resolve(ProcessHandle.current().pid() + "-" + RUNS.incrementAndGet()));
            Files.writeString(run.resolve("owner"), Long.toString(ProcessHandle.current().pid()));
            Path data = run.resolve("data");
            try {
                withLock(cacheRoot().resolve("clusters.lock"), () -> copyTree(cluster(init), data));
                Instance in = start(data, port);
                Runtime.getRuntime().addShutdownHook(in.hook);
                return in;
            } catch (RuntimeException e) {
                deleteTree(run);
                throw e;
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** starts postgres on data, on a free port of localhost only, waiting until it accepts connections */
    static Instance start(Path data) { return start(data, 0); }

    /** starts postgres on data, on requested of localhost or a free port when it is 0. a free port can
     *  be taken before postgres binds it, so that case retries; a requested port gets one attempt */
    static Instance start(Path data, int requested) {
        IllegalStateException last = null;
        for (int attempt = 0; attempt < (requested == 0 ? 3 : 1); attempt++) {
            try {
                int port = requested == 0 ? freePort() : requested;
                Path log = data.resolve("server.log");
                // tuned for throwaway data: no fsync
                List<String> options = new ArrayList<>(List.of("-p", Integer.toString(port), "-h", "localhost", "-F",
                    "-c", "synchronous_commit=off", "-c", "full_page_writes=off", "-c", "max_connections=200"));
                Process p;
                if (windows()) {
                    // postgres refuses to run with administrator rights, which pg_ctl drops before starting it
                    p = new ProcessBuilder(bin("pg_ctl"), "start", "-D", data.toString(), "-l", log.toString(),
                        "-o", String.join(" ", options))
                        .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                } else {
                    // no unix socket
                    List<String> cmd = new ArrayList<>(List.of(bin("postgres"), "-D", data.toString(), "-k", ""));
                    cmd.addAll(options);
                    p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log.toFile()).start();
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (System.nanoTime() < deadline) {
                    // on windows p is pg_ctl, which exits once postgres is launched
                    if (windows() ? !p.isAlive() && p.exitValue() != 0 : !p.isAlive()) break;
                    if (ready(data)) {
                        Optional<ProcessHandle> postmaster = windows() ? postmaster(data) : Optional.of(p.toHandle());
                        if (postmaster.isPresent()) return new Instance(data, port, postmaster.get());
                    }
                    Thread.sleep(10);
                }
                stopServer(data, postmaster(data).orElse(p.toHandle()));
                last = new IllegalStateException("postgres did not start:\n" + Files.readString(log));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
        throw last;
    }

    // clusters

    /** the database the init files load into. createDatabase copies it, which postgres
     *  allows only while nothing is connected to it */
    public static final String DATABASE = "test";

    /** raised when what a cluster holds for the same init files changes */
    private static final int FORMAT = 2;

    private static final int KEEP_CLUSTERS = 3;

    /** what identifies the cluster for init: the binaries, and each file's contents in order */
    public static String clusterKey(List<Path> init) throws IOException {
        StringBuilder sb = new StringBuilder("format " + FORMAT + "\nbinaries " + binaries().getFileName() + "\n");
        for (Path f : init) sb.append("file ").append(sha256(Files.readString(f))).append('\n');
        return sha256(sb.toString()).substring(0, 16);
    }

    /** the stopped cluster for init, built if the cache lacks it. callers hold clusters.lock */
    private static Path cluster(List<Path> init) throws IOException, InterruptedException {
        Path clusters = cacheRoot().resolve("clusters");
        Path dir = clusters.resolve(clusterKey(init));
        if (!Files.isDirectory(dir)) {
            Files.createDirectories(clusters);
            // a build directory left here was abandoned: builds happen only under the lock
            try (Stream<Path> s = Files.list(clusters)) { s.filter(p -> p.getFileName().toString().startsWith("build-")).forEach(Server::deleteTree); }
            Path build = Files.createTempDirectory(clusters, "build-");
            Path data = build.resolve("data");
            try {
                initdb(data);
                Instance in = start(data);
                try {
                    load(in, init);
                } finally {
                    stopServer(data, in.process, "fast");
                }
            } catch (RuntimeException e) {
                deleteTree(build);
                throw e;
            }
            Files.deleteIfExists(data.resolve("server.log"));
            Files.move(data, dir, StandardCopyOption.ATOMIC_MOVE);
            deleteTree(build);
            prune(clusters);
        }
        Files.setLastModifiedTime(dir, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis()));
        return dir;
    }

    /** removes all but the most recently used clusters */
    private static void prune(Path clusters) throws IOException {
        List<Path> dirs = new ArrayList<>();
        try (Stream<Path> s = Files.list(clusters)) { s.filter(p -> Files.isDirectory(p) && !p.getFileName().toString().startsWith("build-")).forEach(dirs::add); }
        dirs.sort(Comparator.comparing((Path p) -> p.toFile().lastModified()).reversed());
        for (int i = KEEP_CLUSTERS; i < dirs.size(); i++) deleteTree(dirs.get(i));
    }

    static java.sql.Connection connect(Instance in, String database) throws java.sql.SQLException {
        return java.sql.DriverManager.getConnection("jdbc:postgresql://localhost:" + in.port + "/" + database + "?user=postgres");
    }

    /** creates the database and runs the init files on it */
    private static void load(Instance in, List<Path> init) {
        try {
            try (java.sql.Connection con = connect(in, "postgres"); java.sql.Statement st = con.createStatement()) {
                st.execute("CREATE DATABASE " + DATABASE);
            }
            // a session per file, as psql runs them: settings like search_path end with the file
            for (Path f : init) try (java.sql.Connection con = connect(in, DATABASE)) { loadFile(con, f); }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static final java.util.regex.Pattern COPY_STDIN = java.util.regex.Pattern.compile("(?i)copy\\s.+\\sfrom\\s+stdin\\s*;\\s*");

    /** runs a sql file as psql would: psql commands are skipped, and COPY ... FROM stdin reads the
     *  data lines after it, up to \\. as pg_dump writes them. a failing statement is named with its line */
    static void loadFile(java.sql.Connection con, Path file) throws IOException, java.sql.SQLException {
        String[] lines = Files.readString(file).split("\r?\n", -1);
        String name = file.getFileName().toString();
        StringBuilder sql = new StringBuilder();
        int first = 1;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (COPY_STDIN.matcher(line).matches()) {
                runSql(con, sql.toString(), name, first);
                StringBuilder data = new StringBuilder();
                int j = i + 1;
                while (j < lines.length && !lines[j].equals("\\.")) data.append(lines[j++]).append('\n');
                try {
                    con.unwrap(org.postgresql.PGConnection.class).getCopyAPI()
                        .copyIn(line.trim().replaceAll(";$", ""), new java.io.StringReader(data.toString()));
                } catch (java.sql.SQLException e) {
                    throw new java.sql.SQLException(e.getMessage() + "\n  at " + name + ":" + (i + 1), e.getSQLState(), e);
                }
                sql.setLength(0);
                i = j;
                first = j + 2;
                continue;
            }
            // psql commands become blank lines, so lines keep their numbers
            sql.append(line.startsWith("\\") ? "" : line).append('\n');
        }
        runSql(con, sql.toString(), name, first);
    }

    private static void runSql(java.sql.Connection con, String text, String file, int firstLine) throws java.sql.SQLException {
        List<Integer> starts = new ArrayList<>();
        List<String> stmts = splitStatements(text, starts);
        int line = firstLine, pos = 0;
        try (java.sql.Statement st = con.createStatement()) {
            for (int k = 0; k < stmts.size(); k++) {
                for (int start = starts.get(k); pos < start; pos++) if (text.charAt(pos) == '\n') line++;
                try {
                    st.execute(stmts.get(k));
                } catch (java.sql.SQLException e) {
                    throw new java.sql.SQLException(e.getMessage() + "\n  at " + file + ":" + line + "\n  in: " + stmts.get(k), e.getSQLState(), e);
                }
            }
        }
    }

    /** creates database name on in as a copy of the loaded database, unless it exists */
    public static void createDatabase(Instance in, String name) {
        try (java.sql.Connection con = connect(in, "postgres"); java.sql.Statement st = con.createStatement()) {
            try (java.sql.ResultSet rs = st.executeQuery("SELECT 1 FROM pg_database WHERE datname = '" + name.replace("'", "''") + "'")) {
                if (rs.next()) return;
            }
            // file_copy skips writing the copy to the wal, which is faster with fsync off. postgres 15 added it
            boolean fileCopy;
            try (java.sql.ResultSet rs = st.executeQuery("SHOW server_version_num")) {
                fileCopy = rs.next() && Integer.parseInt(rs.getString(1)) >= 150000;
            }
            st.execute("CREATE DATABASE \"" + name.replace("\"", "\"\"") + "\" TEMPLATE " + DATABASE + (fileCopy ? " STRATEGY FILE_COPY" : ""));
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /** copies a directory tree: a copy-on-write clone where the file system has one */
    static void copyTree(Path from, Path to) throws IOException, InterruptedException {
        if (windows()) { copyFiles(from, to); return; }
        Path log = Files.createTempFile("cp", ".log");
        try {
            String[] cmd = os().equals("darwin") ? new String[]{"cp", "-c", "-R", from.toString(), to.toString()}
                : new String[]{"cp", "-a", "--reflink=auto", from.toString(), to.toString()};
            try { run(log, cmd); return; } catch (IllegalStateException | IOException e) { deleteTree(to); }
        } finally {
            Files.deleteIfExists(log);
        }
        copyFiles(from, to);
    }

    /** copies a directory tree file by file, keeping permissions: postgres refuses a data directory others can read */
    static void copyFiles(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : (Iterable<Path>) s::iterator) {
                // parents come first, so each directory exists before its contents
                Files.copy(p, to.resolve(from.relativize(p).toString()), StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
    }

    /** postgres writes "ready" as postmaster.pid's status line once it accepts connections */
    private static boolean ready(Path data) {
        try {
            List<String> lines = Files.readAllLines(data.resolve("postmaster.pid"));
            return lines.size() >= 8 && lines.get(7).trim().equals("ready");
        } catch (IOException e) {
            return false;
        }
    }

    /** how long a run directory may lack its owner file: launch writes it right after creating the directory */
    private static final long OWNERLESS_GRACE_MILLIS = TimeUnit.MINUTES.toMillis(1);

    /** stops and removes servers whose owning JVM has exited */
    public static void cleanStale() {
        Path runs = cacheRoot().resolve("run");
        if (!Files.isDirectory(runs)) return;
        List<Path> dirs = new ArrayList<>();
        try (Stream<Path> s = Files.list(runs)) { s.forEach(dirs::add); } catch (IOException e) { return; }
        for (Path run : dirs) {
            long owner;
            try { owner = Long.parseLong(Files.readString(run.resolve("owner")).trim()); }
            catch (IOException | NumberFormatException e) {
                // a directory just created by another launch has no owner yet
                if (System.currentTimeMillis() - run.toFile().lastModified() < OWNERLESS_GRACE_MILLIS) continue;
                owner = -1;
            }
            if (owner > 0 && ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false)) continue;
            Path data = run.resolve("data");
            postmaster(data).ifPresent(h -> stopServer(data, h));
            deleteTree(run);
        }
    }

    /** the running postmaster of data, from its postmaster.pid */
    private static Optional<ProcessHandle> postmaster(Path data) {
        try {
            List<String> lines = Files.readAllLines(data.resolve("postmaster.pid"));
            if (lines.isEmpty()) return Optional.empty();
            // a stale pid may belong to another process by now
            return ProcessHandle.of(Long.parseLong(lines.get(0).trim()))
                .filter(h -> h.info().command().map(c -> c.endsWith("/postgres") || c.endsWith("\\postgres.exe")).orElse(false));
        } catch (IOException | NumberFormatException e) {
            return Optional.empty();
        }
    }

    // files

    static void deleteTree(Path dir) {
        if (!Files.exists(dir)) return;
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> { try { Files.deleteIfExists(p); } catch (IOException e) { /* best effort */ } });
        } catch (IOException e) {
            /* best effort */
        }
    }

    static String sha256(String s) { return digest("SHA-256", s.getBytes(StandardCharsets.UTF_8)); }

    static String digest(String algorithm, byte[] bytes) {
        try {
            byte[] h = MessageDigest.getInstance(algorithm).digest(bytes);
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** splits a script into statements on semicolons outside quotes, comments and dollar
     *  quotes. starts, when given, receives each statement's offset in sql */
    static List<String> splitStatements(String sql, List<Integer> starts) {
        int n = sql.length();
        List<String> out = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        int[] start = {-1};
        Runnable flush = () -> {
            String stmt = sb.toString().trim();
            if (!stmt.isBlank()) { out.add(stmt); if (starts != null) starts.add(start[0]); }
            sb.setLength(0);
            start[0] = -1;
        };
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (c == ';') { flush.run(); i++; continue; }
            boolean comment = i + 1 < n && ((c == '-' && sql.charAt(i + 1) == '-') || (c == '/' && sql.charAt(i + 1) == '*'));
            if (start[0] < 0 && !comment && !Character.isWhitespace(c)) start[0] = i;
            if (c == '?' && i + 1 < n && sql.charAt(i + 1) == '?') { sb.append('?'); i += 2; continue; }
            if (c == '\'' || c == '"') {
                boolean escapes = c == '\'' && i > 0 && (sql.charAt(i - 1) == 'e' || sql.charAt(i - 1) == 'E')
                    && !(i >= 2 && Character.isLetterOrDigit(sql.charAt(i - 2)));
                int j = i + 1;
                int end;
                while (true) {
                    if (j >= n) { end = n; break; }
                    char d = sql.charAt(j);
                    if (escapes && d == '\\') { j += 2; continue; }
                    if (d == c && j + 1 < n && sql.charAt(j + 1) == c) { j += 2; continue; }
                    if (d == c) { end = j + 1; break; }
                    j++;
                }
                sb.append(sql, i, Math.min(end, n));
                i = end;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int e = sql.indexOf('\n', i);
                i = e < 0 ? n : e;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int e = sql.indexOf("*/", i + 2);
                i = e < 0 ? n : e + 2;
                continue;
            }
            if (c == '$') {
                Matcher m = Pattern.compile("^\\$[A-Za-z_]*\\$").matcher(sql.substring(i));
                if (m.find()) {
                    String tag = m.group();
                    int close = sql.indexOf(tag, i + tag.length());
                    int end = close < 0 ? n : close + tag.length();
                    sb.append(sql, i, end);
                    i = end;
                    continue;
                }
            }
            sb.append(c);
            i++;
        }
        flush.run();
        return out;
    }
}
