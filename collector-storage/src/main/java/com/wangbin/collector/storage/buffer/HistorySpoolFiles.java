package com.wangbin.collector.storage.buffer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryFlag;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumSet;
import java.util.List;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** 历史暂存专用目录。只认当前服务身份，不接管现有共享目录，也不递归修改任何既有权限。 */
final class HistorySpoolFiles implements AutoCloseable {
    /** 锁文件只标明本目录的用途，不保存连接参数。 */
    static final String LOCK = "history-v1.lock";
    /** 帧尾的 SHA-256 校验字节数。 */
    static final int HASH_BYTES = 32;
    private final Path root;
    private final UserPrincipal owner;
    private final boolean unix;
    private final Object directoryKey;
    private final FileChannel channel;
    private final FileLock lock;
    final boolean fresh;

    HistorySpoolFiles(String directory) throws IOException {
        root = Path.of(directory);
        require(root.isAbsolute() && root.getNameCount() >= 2 && root.equals(root.normalize())
                && !directory.startsWith("\\\\") && !directory.startsWith("//"));
        for (Path part : root) {
            String name = part.toString();
            require(!name.contains(":") && !name.endsWith(".") && !name.endsWith(" "));
        }
        verifyAncestors(root.getParent());
        unix = root.getFileSystem().supportedFileAttributeViews().contains("unix");
        owner = serviceOwner();
        if (Files.notExists(root, NOFOLLOW_LINKS)) create(root, true);
        directoryKey = identity(check(root, true));
        Path marker = root.resolve(LOCK);
        fresh = Files.notExists(marker, NOFOLLOW_LINKS);
        if (fresh) {
            try (var entries = Files.newDirectoryStream(root)) {
                require(!entries.iterator().hasNext());
            }
            create(marker, false);
        }
        require(check(marker, false).size() == 0);
        channel = FileChannel.open(marker, WRITE, NOFOLLOW_LINKS);
        try {
            lock = channel.tryLock();
            require(lock != null);
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    /** Windows 文件系统可能不提供 fileKey，另核对创建时间和目录所有者、锁及链接属性。 */
    private Object identity(BasicFileAttributes attributes) throws IOException {
        if (attributes.fileKey() != null) return attributes.fileKey();
        require(!unix && attributes.creationTime().toMillis() > 0);
        return attributes.creationTime();
    }

    private UserPrincipal serviceOwner() throws IOException {
        var lookup = root.getFileSystem().getUserPrincipalLookupService();
        try {
            if (unix) {
                return lookup.lookupPrincipalByName(Long.toString(new com.sun.security.auth.module.UnixSystem().getUid()));
            }
            var identity = new com.sun.security.auth.module.NTSystem();
            String domain = identity.getDomain();
            return lookup.lookupPrincipalByName(domain == null || domain.isBlank() ? identity.getName()
                    : domain + "\\" + identity.getName());
        } catch (LinkageError unavailable) {
            throw new IOException("无法核实服务所有者");
        }
    }

    private void verifyAncestors(Path path) throws IOException {
        for (Path cursor = path; cursor != null; cursor = cursor.getParent()) {
            var attributes = Files.readAttributes(cursor, BasicFileAttributes.class, NOFOLLOW_LINKS);
            require(attributes.isDirectory() && !attributes.isOther() && !attributes.isSymbolicLink());
        }
        require(path.toRealPath().equals(path.toRealPath(NOFOLLOW_LINKS)));
    }

    private void create(Path path, boolean directory) throws IOException {
        if (unix) {
            var mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------"));
            if (directory) Files.createDirectory(path, mode);
            else Files.createFile(path, mode);
        } else {
            if (directory) Files.createDirectory(path);
            else Files.createFile(path);
            var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW_LINKS);
            require(acl != null && owner.equals(acl.getOwner()));
            var entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                    .setPermissions(EnumSet.allOf(AclEntryPermission.class));
            if (directory) entry.setFlags(AclEntryFlag.DIRECTORY_INHERIT, AclEntryFlag.FILE_INHERIT);
            acl.setAcl(List.of(entry.build()));
        }
        check(path, directory);
    }

    private BasicFileAttributes check(Path path, boolean directory) throws IOException {
        var attributes = Files.readAttributes(path, BasicFileAttributes.class, NOFOLLOW_LINKS);
        require(!attributes.isOther() && !attributes.isSymbolicLink()
                && (directory ? attributes.isDirectory() : attributes.isRegularFile())
                && owner.equals(Files.getOwner(path, NOFOLLOW_LINKS)));
        if (unix) {
            require(Files.getPosixFilePermissions(path, NOFOLLOW_LINKS).equals(
                    PosixFilePermissions.fromString(directory ? "rwx------" : "rw-------")));
            if (!directory) require(Integer.valueOf(1).equals(Files.getAttribute(path, "unix:nlink", NOFOLLOW_LINKS)));
        } else {
            var acl = Files.getFileAttributeView(path, AclFileAttributeView.class, NOFOLLOW_LINKS);
            require(acl != null && !acl.getAcl().isEmpty() && acl.getAcl().stream().noneMatch(
                    entry -> entry.type() == AclEntryType.ALLOW && !owner.equals(entry.principal())));
        }
        return attributes;
    }

    Path directory() throws IOException {
        verifyAncestors(root);
        require(lock.isValid() && directoryKey.equals(identity(check(root, true))));
        return root;
    }

    long size(String name) throws IOException {
        return check(directory().resolve(name), false).size();
    }

    byte[] read(String name, int limit) throws IOException {
        Path path = directory().resolve(name);
        var before = check(path, false);
        require(before.size() > HASH_BYTES && before.size() <= limit);
        byte[] payload = new byte[(int) before.size() - HASH_BYTES];
        byte[] signature = new byte[HASH_BYTES];
        try (var input = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            for (byte[] bytes : List.of(payload, signature)) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) require(input.read(buffer) > 0);
            }
            require(input.size() == before.size());
        }
        require(identity(before).equals(identity(check(path, false))) && MessageDigest.isEqual(signature, hash(payload)));
        return payload;
    }

    /** 同目录独占临时文件，先强制落盘再原子发布；不支持原子替换时拒绝降级。 */
    void publish(String name, byte[] payload, boolean replace) throws IOException {
        Path target = directory().resolve(name);
        Path temp = root.resolve(name + ".tmp");
        if (replace) check(target, false);
        else require(Files.notExists(target, NOFOLLOW_LINKS));
        create(temp, false);
        try (var out = FileChannel.open(temp, WRITE, NOFOLLOW_LINKS)) {
            for (byte[] bytes : List.of(payload, hash(payload))) {
                var buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) require(out.write(buffer) > 0);
            }
            out.force(true);
        }
        directory();
        check(temp, false);
        Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        forceDirectory();
    }

    void finish(String unpublished, String name) throws IOException {
        Path path = directory().resolve(unpublished);
        Path target = root.resolve(name);
        check(path, false);
        require(Files.notExists(target, NOFOLLOW_LINKS));
        Files.move(path, target, StandardCopyOption.ATOMIC_MOVE);
        forceDirectory();
    }

    void remove(String name) throws IOException {
        Path path = directory().resolve(name);
        check(path, false);
        Files.delete(path);
        forceDirectory();
    }

    private void forceDirectory() throws IOException {
        if (unix) {
            try (var dir = FileChannel.open(directory(), READ)) { dir.force(true); }
        }
    }

    static byte[] hash(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("缺少历史校验算法", impossible);
        }
    }

    static void require(boolean valid) throws IOException {
        if (!valid) throw new IOException("历史暂存安全或完整性核验失败");
    }

    @Override
    public void close() throws IOException {
        channel.close();
    }
}
