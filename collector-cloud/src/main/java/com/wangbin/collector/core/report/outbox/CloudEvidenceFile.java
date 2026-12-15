package com.wangbin.collector.core.report.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.wangbin.collector.core.report.config.CloudReconciliationProperties;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 只追加的本地证据；长度、目标绑定的前序摘要和批次构成一帧，不保存上报正文或重放命令。 */
final class CloudEvidenceFile implements AutoCloseable {
    /** 单帧最大字节数，恢复时先判界再分配。 */
    private static final int MAX_FRAME = 2 * 1024 * 1024;
    /** 限制恢复后驻留元数据规模。 */
    private static final int MAX_EVENTS = 150_000;
    /** 帧链的固定摘要字节数。 */
    private static final int DIGEST_SIZE = 32;
    private final ObjectMapper mapper = new ObjectMapper();
    private final long quota;
    private final FileChannel channel;
    private final FileLock lock;
    private byte[] tail;
    private long offset;
    private int count;

    CloudEvidenceFile(CloudReconciliationProperties settings, String prefix) throws IOException {
        if (settings.getTargetId() == null || !settings.getTargetId().matches("[A-Za-z0-9_.:-]{1,96}")
                || settings.getMaxMiB() < 1 || settings.getMaxMiB() > 64 || settings.getDirectory() == null) {
            throw new IOException("缺少有效的独立证据配置");
        }
        quota = settings.getMaxMiB() * 1024L * 1024L;
        tail = digest(settings.getTargetId().getBytes(StandardCharsets.UTF_8), prefix.getBytes(StandardCharsets.UTF_8));
        Path dir = Path.of(settings.getDirectory());
        if (!dir.isAbsolute() || dir.getParent() == null || !dir.equals(dir.normalize())
                || dir.toString().startsWith("\\\\") || !dir.equals(dir.toRealPath())
                || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) throw new IOException("证据目录不可用");
        requirePrivate(dir);
        Path file = dir.resolve("cloud-result-v1.bin");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new IOException("证据文件类型无效");
            requirePrivate(file);
        }
        var options = java.util.Set.<java.nio.file.OpenOption>of(StandardOpenOption.READ, StandardOpenOption.WRITE,
                StandardOpenOption.CREATE, LinkOption.NOFOLLOW_LINKS);
        channel = Files.getFileAttributeView(dir, PosixFileAttributeView.class) == null
                ? FileChannel.open(file, options)
                : FileChannel.open(file, options, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            requirePrivate(file);
            lock = channel.tryLock();
            if (lock == null || channel.size() > quota) throw new IOException("证据被占用或超过额度");
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    private static void requirePrivate(Path path) throws IOException {
        var owner = Files.getOwner(path, LinkOption.NOFOLLOW_LINKS);
        if (!owner.equals(path.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name")))) throw new IOException("证据归属不明");
        var posix = Files.getFileAttributeView(path, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (posix != null) {
            if (posix.readAttributes().permissions().stream().anyMatch(p -> !p.name().startsWith("OWNER_"))) {
                throw new IOException("证据权限过宽");
            }
            if (!Files.isDirectory(path) && !Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink"))) {
                throw new IOException("拒绝硬链接证据");
            }
        } else {
            var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
            if (acl == null || acl.getAcl().stream().anyMatch(entry -> entry.type() == AclEntryType.ALLOW
                    && !entry.principal().equals(owner))) throw new IOException("证据访问控制不明");
        }
    }

    List<CloudReportEvidence.Fact> restore() throws IOException {
        List<CloudReportEvidence.Fact> facts = new ArrayList<>();
        while (offset < channel.size()) {
            int size = read(Integer.BYTES).getInt();
            if (size <= 0 || size > MAX_FRAME) throw new IOException("证据帧长度无效");
            byte[] body = read(size).array();
            byte[] hash = digest(tail, body);
            if (!MessageDigest.isEqual(hash, read(DIGEST_SIZE).array())) throw new IOException("证据不连续或目标不符");
            var events = mapper.readValue(body, CloudReportEvidence.Fact[].class);
            if (events.length == 0 || events.length > CloudReportEvidence.BATCH || count + events.length > MAX_EVENTS) {
                throw new IOException("证据数量超限");
            }
            facts.addAll(Arrays.asList(events));
            count += events.length;
            tail = hash;
        }
        return List.copyOf(facts);
    }

    private ByteBuffer read(int size) throws IOException {
        ByteBuffer bytes = ByteBuffer.allocate(size);
        while (bytes.hasRemaining()) {
            int n = channel.read(bytes, offset);
            if (n <= 0) throw new IOException("证据帧截断");
            offset += n;
        }
        return bytes.flip();
    }

    void append(List<CloudReportEvidence.Fact> batch) throws IOException {
        byte[] body = mapper.writeValueAsBytes(batch);
        int length = Integer.BYTES + body.length + DIGEST_SIZE;
        if (!lock.isValid() || offset != channel.size() || body.length > MAX_FRAME
                || offset + length > quota || count + batch.size() > MAX_EVENTS) throw new IOException("证据额度或位置异常");
        byte[] hash = digest(tail, body);
        ByteBuffer bytes = ByteBuffer.allocate(length).putInt(body.length).put(body).put(hash).flip();
        while (bytes.hasRemaining()) {
            int n = channel.write(bytes, offset);
            if (n <= 0) throw new IOException("证据写入未完成");
            offset += n;
        }
        channel.force(true);
        tail = hash;
        count += batch.size();
    }

    private static byte[] digest(byte[] previous, byte[] value) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update(previous);
            hash.update((byte) 0);
            return hash.digest(value);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
