package com.wangbin.collector.config.sqlite.database;

import com.wangbin.collector.core.config.persistence.ConfigurationArchives;
import org.sqlite.SQLiteConnection;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** 仅操作物理快照。安装标识来自数据库，客户端不能提供目录、文件名或替换现役库。 */
public final class SqliteArchives implements ConfigurationArchives {
    private static final int CAPACITY = 12;
    private static final long RESERVE = 64L * 1024 * 1024;
    private static final long MAX_BYTES = 512L * 1024 * 1024;
    private static final String IMAGE = "configuration.db";
    private static final String RECEIPT = "snapshot.meta";
    private static final String ID = "[0-9a-f]{32}";
    private final SqliteDatabase database;
    private final Path root;
    private final AtomicBoolean busy = new AtomicBoolean();

    public SqliteArchives(SqliteDatabase database) {
        this.database = database;
        this.root = database.path().resolveSibling("configuration-archives");
    }

    @Override public Overview archiveOverview() {
        return exclusive(() -> {
            try (Connection source = database.openConnection()) { return overview(state(source)); }
        });
    }

    @Override public Entry createArchive(String expectedRevision) {
        return exclusive(() -> {
            // 保留写锁的连接不参与 backup；另一条只读连接在 WAL 下读取同一个已提交视图。
            try (Connection gate = database.openConnection(); var lock = gate.createStatement()) {
                lock.execute("BEGIN IMMEDIATE");
                try (Connection source = database.openConnection()) {
                    State current = state(source);
                    require(current.revision().equals(expectedRevision));
                    Overview view = overview(current);
                    require(current.bytes() <= MAX_BYTES && view.freeBytes() >= view.requiredBytes() && view.availableSlots() > 0);
                    String id = UUID.randomUUID().toString().replace("-", "");
                    Path dir = root.resolve(id);
                    SqliteFileSecurity.createPrivateDirectory(dir);
                    Path image = dir.resolve(IMAGE);
                    createFile(image);
                    int code = source.unwrap(SQLiteConnection.class).getDatabase().backup("main", image.toString(), null, 25, 10, 128);
                    require(code == 0);
                    sync(image);
                    State copied = verify(image);
                    require(current.equals(copied));
                    Entry entry = new Entry(id, Instant.now().toString(), copied.schema(), copied.revision(), Files.size(image), hash(image));
                    Path meta = dir.resolve(RECEIPT);
                    createFile(meta);
                    Files.writeString(meta, String.join("\n", id, current.installation(), entry.createdAt(),
                            Integer.toString(entry.schema()), entry.revision(), Long.toString(entry.bytes()), entry.sha256()),
                            StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    sync(meta);
                    return read(dir, current.installation());
                } finally { lock.execute("ROLLBACK"); }
            }
        });
    }

    @Override public Inspection inspectArchive(String id) {
        return exclusive(() -> inspect(id, null, null, false));
    }

    @Override public Inspection rehearseArchive(String id, String expectedHash, String expectedRevision) {
        return exclusive(() -> inspect(id, expectedHash, expectedRevision, true));
    }

    private Inspection inspect(String id, String expectedHash, String expectedRevision, boolean restore) throws Exception {
        require(id != null && id.matches(ID));
        try (Connection source = database.openConnection()) {
            State live = state(source);
            Path dir = root.resolve(id);
            Entry entry = read(dir, live.installation());
            Path file = dir.resolve(IMAGE);
            require(hash(file).equals(entry.sha256()));
            State snapshot = verify(file);
            require(snapshot.installation().equals(live.installation()) && snapshot.schema() == entry.schema()
                    && snapshot.revision().equals(entry.revision()) && snapshot.bytes() == entry.bytes());
            boolean compatible = snapshot.schema() == live.schema();
            boolean space = Files.getFileStore(root).getUsableSpace() >= entry.bytes() + RESERVE;
            String copyId = null;
            if (restore) {
                require(space && compatible && entry.sha256().equals(expectedHash) && live.revision().equals(expectedRevision));
                // 同一备份仅保留一次隔离演练。已有副本只复核，不覆盖、不拼接外部路径。
                Path isolated = dir.resolve("rehearsal");
                Path copy = isolated.resolve(IMAGE);
                if (Files.notExists(isolated, LinkOption.NOFOLLOW_LINKS)) {
                    SqliteFileSecurity.createPrivateDirectory(isolated);
                    createFile(copy);
                    try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS);
                         var out = Files.newOutputStream(copy, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                        in.transferTo(out);
                    }
                    sync(copy);
                }
                trusted(isolated, true);
                require(hash(copy).equals(expectedHash) && verify(copy).equals(snapshot));
                require(state(source).equals(live));
                copyId = id;
            }
            return new Inspection(entry, live.revision(), snapshot.revision().equals(live.revision()), space, compatible, copyId);
        }
    }

    private Overview overview(State current) throws IOException {
        List<Entry> entries = new ArrayList<>();
        int used = 0;
        try (var contents = Files.newDirectoryStream(root)) {
            for (Path dir : contents) {
                if (++used > CAPACITY) throw new IllegalStateException("备份目录条目超限");
                try { entries.add(read(dir, current.installation())); }
                catch (IOException | RuntimeException invalid) { /* 保留异常条目并占用槽位，不能冒充可恢复副本。 */ }
            }
        }
        entries.sort(Comparator.comparing((Entry item) -> Instant.parse(item.createdAt())).reversed());
        return new Overview(current.schema(), current.revision(), current.bytes() + RESERVE,
                Files.getFileStore(root).getUsableSpace(), current.bytes() > MAX_BYTES ? 0 : CAPACITY - used,
                List.copyOf(entries), used - entries.size());
    }

    private static Entry read(Path dir, String installation) throws IOException {
        String id = dir.getFileName().toString();
        require(id.matches(ID));
        trusted(dir, true);
        Path meta = dir.resolve(RECEIPT);
        Path image = dir.resolve(IMAGE);
        trusted(meta, false);
        trusted(image, false);
        require(Files.size(meta) <= 1024);
        List<String> fields = Files.readAllLines(meta);
        require(fields.size() == 7 && id.equals(fields.get(0)) && installation.equals(fields.get(1))
                && fields.get(4).matches("[0-9]{1,19}") && fields.get(6).matches("[a-f0-9]{64}"));
        long bytes = Long.parseLong(fields.get(5));
        require(bytes > 0 && bytes <= MAX_BYTES && Files.size(image) == bytes);
        return new Entry(id, Instant.parse(fields.get(2)).toString(), Integer.parseInt(fields.get(3)), fields.get(4), bytes, fields.get(6));
    }

    private State verify(Path file) throws Exception {
        trusted(file, false);
        for (String suffix : List.of("-wal", "-shm", "-journal")) {
            require(Files.notExists(file.resolveSibling(IMAGE + suffix), LinkOption.NOFOLLOW_LINKS));
        }
        try (Connection copy = DriverManager.getConnection("jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1")) {
            database.validateSchema(copy);
            try (var statement = copy.createStatement(); var rows = statement.executeQuery("PRAGMA integrity_check")) {
                require(rows.next() && "ok".equals(rows.getString(1)) && !rows.next());
            }
            return state(copy);
        }
    }

    private static State state(Connection connection) throws SQLException {
        try (var query = connection.createStatement(); var row = query.executeQuery("""
                SELECT installation_id, (SELECT user_version FROM pragma_user_version),
                       (SELECT COALESCE(MAX(revision),0) FROM dc_config_revision),
                       (SELECT page_count FROM pragma_page_count) * (SELECT page_size FROM pragma_page_size)
                  FROM dc_installation WHERE singleton=1
                """)) {
            require(row.next() && row.getString(1).matches(ID));
            return new State(row.getString(1), row.getInt(2), row.getString(3), row.getLong(4));
        }
    }

    private static String hash(Path file) throws IOException, NoSuchAlgorithmException {
        trusted(file, false);
        require(Files.size(file) > 0 && Files.size(file) <= MAX_BYTES);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            for (int n; (n = in.read(buffer)) != -1;) digest.update(buffer, 0, n);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void createFile(Path file) throws IOException {
        Files.createFile(file);
        SqliteFileSecurity.restrict(file, false);
    }

    private static void sync(Path file) throws IOException {
        trusted(file, false);
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) { channel.force(true); }
    }

    private static void trusted(Path path, boolean directory) throws IOException {
        SqliteFileSecurity.rejectLinks(path);
        require(directory ? Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) : Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS));
        if (!directory && Files.getFileStore(path).supportsFileAttributeView("unix")) {
            require(Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)));
        }
        SqliteFileSecurity.requireWritable(path);
        SqliteFileSecurity.restrict(path, directory);
    }

    private <T> T exclusive(Operation<T> action) {
        if (!busy.compareAndSet(false, true)) throw new IllegalStateException("备份操作繁忙");
        try {
            SqliteFileSecurity.rejectLinks(root);
            if (Files.notExists(root, LinkOption.NOFOLLOW_LINKS)) SqliteFileSecurity.createPrivateDirectory(root);
            trusted(root, true);
            return action.run();
        } catch (Exception exception) {
            throw new IllegalStateException("备份或隔离恢复未确认，请检查归属、版本、修订、完整性和磁盘空间");
        } finally { busy.set(false); }
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalStateException("物理备份校验未通过");
    }

    private record State(String installation, int schema, String revision, long bytes) { }
    @FunctionalInterface private interface Operation<T> { T run() throws Exception; }
}
