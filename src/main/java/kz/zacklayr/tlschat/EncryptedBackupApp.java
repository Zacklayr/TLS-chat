package kz.zacklayr.tlschat;

import javax.crypto.Cipher;
import javax.crypto.CipherOutputStream;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.nio.file.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.zip.*;

/** Offline encrypted backups. Restore never imports a database or changes live application data. */
public final class EncryptedBackupApp {
    private static final byte[] MAGIC = "TLSCHAT1".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final int NONCE_BYTES = 12;
    // Bound untrusted archives, including highly compressed ZIP bombs.
    private static final long MAX_RESTORED_BYTES = 20L * 1024 * 1024 * 1024;
    private static final int MAX_ENTRIES = 100_000;
    private EncryptedBackupApp() { }

    public static void main(String[] args) throws Exception {
        String encodedKey = System.getenv("BACKUP_ENCRYPTION_KEY");
        if (encodedKey == null || encodedKey.isBlank())
            throw new IllegalStateException("BACKUP_ENCRYPTION_KEY must contain a base64 32-byte key");
        byte[] key = Base64.getDecoder().decode(encodedKey);
        validateKey(key);
        if (args.length == 3 && args[0].equals("--restore")) {
            System.out.println(restoreBackup(Path.of(args[1]), Path.of(args[2]), key));
            return;
        }
        Path source = Path.of(System.getenv().getOrDefault("BACKUP_SOURCE_DIR", ".")).toAbsolutePath().normalize();
        Path output = Path.of(System.getenv().getOrDefault("BACKUP_OUTPUT_DIR", "backups")).toAbsolutePath().normalize();
        if (args.length == 1 && args[0].equals("--stdin")) {
            Files.createDirectories(output);
            Path encrypted = output.resolve("tls-chat-" + UUID.randomUUID() + ".backup.enc");
            encrypt(System.in, encrypted, key);
            System.out.println(encrypted);
        } else if (args.length == 2 && args[0].equals("--postgres-dump")) {
            System.out.println(createBackup(source, output, key, Path.of(args[1])));
        } else if (args.length == 0) {
            System.out.println(createBackup(source, output, key));
        } else {
            throw new IllegalArgumentException("Usage: [--postgres-dump FILE | --stdin | --restore BACKUP NEW_DESTINATION]");
        }
    }

    static Path createBackup(Path source, Path output, byte[] key) throws Exception {
        return createBackup(source, output, key, null);
    }

    static Path createBackup(Path source, Path output, byte[] key, Path postgresDump) throws Exception {
        validateKey(key);
        Files.createDirectories(output);
        Path encrypted = output.resolve("tls-chat-" + UUID.randomUUID() + ".zip.enc");
        // ZIP streams directly into encryption: no plaintext archive is written during backup.
        Path partial = Files.createTempFile(output, ".backup-", ".tmp");
        try {
            Cipher cipher = encryptionCipher(key);
            byte[] nonce = cipher.getIV();
            try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(partial))) {
                file.write(MAGIC);
                file.write(nonce);
                try (ZipOutputStream zip = new ZipOutputStream(new CipherOutputStream(file, cipher))) {
                    Path root = source.toRealPath();
                    if (postgresDump == null) {
                        if (Files.exists(root.resolve("tls-chat.db-wal")))
                            throw new IOException("SQLite WAL found: stop/checkpoint the database before backup");
                        addFile(root.resolve("tls-chat.db"), "tls-chat.db", zip);
                    } else {
                        if (!Files.isRegularFile(postgresDump, LinkOption.NOFOLLOW_LINKS))
                            throw new IOException("Postgres dump is not a regular file");
                        addFile(postgresDump, "postgres.dump", zip);
                    }
                    addDirectory(root.resolve("uploads"), "uploads", zip);
                    addDirectory(root.resolve("photos"), "photos", zip);
                }
            }
            Files.move(partial, encrypted);
            return encrypted;
        } finally { Files.deleteIfExists(partial); }
    }

    private static Cipher encryptionCipher(byte[] key) throws Exception {
        byte[] nonce = new byte[NONCE_BYTES];
        new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        return cipher;
    }

    private static void validateKey(byte[] key) {
        if (key == null || key.length != 32) throw new IllegalArgumentException("Backup key must contain exactly 32 bytes");
    }

    private static void addDirectory(Path directory, String prefix, ZipOutputStream zip) throws IOException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Unsafe backup directory: " + directory);
        try (var paths = Files.walk(directory)) {
            for (Path path : paths.toList()) {
                String name = prefix + "/" + directory.relativize(path).toString().replace('\\', '/');
                if (Files.isSymbolicLink(path)) throw new IOException("Symbolic links are not supported: " + path);
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    zip.putNextEntry(new ZipEntry(name.endsWith("/") ? name : name + "/"));
                    zip.closeEntry();
                } else { addFile(path, name, zip); }
            }
        }
    }

    private static void addFile(Path path, String name, ZipOutputStream zip) throws IOException {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe backup file: " + path);
        zip.putNextEntry(new ZipEntry(name));
        try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) { input.transferTo(zip); }
        zip.closeEntry();
    }

    private static void encrypt(InputStream source, Path output, byte[] key) throws Exception {
        Path partial = Files.createTempFile(output.toAbsolutePath().getParent(), ".backup-", ".tmp");
        try {
            Cipher cipher = encryptionCipher(key);
            byte[] nonce = cipher.getIV();
            try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(partial))) {
                file.write(MAGIC);
                file.write(nonce);
                try (CipherOutputStream encrypted = new CipherOutputStream(file, cipher)) { source.transferTo(encrypted); }
            }
            Files.move(partial, output);
        } finally { Files.deleteIfExists(partial); }
    }

    static Path restoreBackup(Path backup, Path destination, byte[] key) throws Exception {
        validateKey(key);
        Path target = destination.toAbsolutePath().normalize();
        Path parent = target.getParent();
        if (parent == null) throw new IOException("Destination must have a parent");
        // Reject links in every existing parent component; require an existing trusted parent.
        for (Path p = parent; p != null; p = p.getParent())
            if (Files.isSymbolicLink(p)) throw new IOException("Destination parent contains a symbolic link");
        if (!Files.isDirectory(parent) || Files.exists(target, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Destination must not exist and its parent must exist");
        Path work = Files.createTempDirectory(parent, ".restore-");
        try {
            Path archive = work.resolve("authenticated.zip");
            decryptAuthenticated(backup, archive, key);
            validateZipTypes(archive);
            Path payload = Files.createDirectory(work.resolve("payload"));
            extract(archive, payload);
            // No REPLACE_EXISTING: an existing destination is never overwritten.
            Files.move(payload, target);
            return target;
        } finally {
            try (var paths = Files.walk(work)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
        }
    }

    private static void decryptAuthenticated(Path backup, Path archive, byte[] key) throws Exception {
        try (InputStream input = new BufferedInputStream(Files.newInputStream(backup));
             OutputStream output = Files.newOutputStream(archive, StandardOpenOption.CREATE_NEW)) {
            if (!Arrays.equals(input.readNBytes(MAGIC.length), MAGIC)) throw new IOException("Invalid backup header");
            byte[] nonce = input.readNBytes(NONCE_BYTES);
            if (nonce.length != NONCE_BYTES) throw new IOException("Truncated backup nonce");
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            byte[] buffer = new byte[64 * 1024];
            for (int n; (n = input.read(buffer)) != -1;) {
                byte[] plain = cipher.update(buffer, 0, n);
                if (plain != null) output.write(plain);
            }
            // Explicit doFinal propagates AEADBadTagException. Never extract before it succeeds.
            output.write(cipher.doFinal());
        }
    }

    // Inspect central-directory Unix modes: java.util.zip does not expose external attributes.
    // ZIP64 is deliberately unsupported, rather than skipping its security metadata.
    private static void validateZipTypes(Path archive) throws IOException {
        try (RandomAccessFile file = new RandomAccessFile(archive.toFile(), "r")) {
            long end = -1;
            for (long p = file.length() - 22, min = Math.max(0, file.length() - 65557); p >= min; p--) {
                file.seek(p);
                if (readLE(file, 4) == 0x06054b50L) {
                    file.seek(p + 20);
                    if (p + 22 + readLE(file, 2) == file.length()) { end = p; break; }
                }
            }
            if (end < 0) throw new IOException("Not a complete ZIP backup (raw stdin dumps cannot be restored)");
            file.seek(end + 4);
            if (readLE(file, 2) != 0 || readLE(file, 2) != 0) throw new IOException("Split ZIP unsupported");
            long diskCount = readLE(file, 2), count = readLE(file, 2);
            long size = readLE(file, 4), offset = readLE(file, 4);
            if (count != diskCount || count == 65535 || offset == 0xffffffffL || size == 0xffffffffL
                    || offset + size != end || count > MAX_ENTRIES) throw new IOException("Unsupported ZIP directory");
            file.seek(offset);
            for (long i = 0; i < count; i++) {
                long start = file.getFilePointer();
                if (readLE(file, 4) != 0x02014b50L) throw new IOException("Invalid ZIP directory");
                file.seek(start + 28);
                long name = readLE(file, 2), extra = readLE(file, 2), comment = readLE(file, 2);
                file.seek(start + 38);
                long attrs = readLE(file, 4);
                long type = (attrs >>> 16) & 0170000;
                if (type != 0 && type != 0100000 && type != 0040000)
                    throw new IOException("ZIP links and special files are forbidden");
                file.seek(start + 46 + name + extra + comment);
                if (file.getFilePointer() > end) throw new IOException("Invalid ZIP entry length");
            }
            if (file.getFilePointer() != end) throw new IOException("Invalid ZIP directory size");
        }
    }

    private static long readLE(RandomAccessFile file, int bytes) throws IOException {
        long value = 0;
        for (int i = 0; i < bytes; i++) value |= (long) file.readUnsignedByte() << (8 * i);
        return value;
    }

    private static void extract(Path archive, Path root) throws IOException {
        Set<String> seen = new HashSet<>();
        long total = 0;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
            var entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                String relative = entry.isDirectory() ? name.substring(0, name.length() - 1) : name;
                if (relative.isEmpty() || name.contains("\\") || name.startsWith("/")) throw new IOException("Unsafe ZIP path");
                for (String part : relative.split("/", -1)) {
                    if (part.isEmpty() || part.equals(".") || part.equals("..") || part.contains(":")
                            || part.endsWith(".") || part.endsWith(" ") || part.chars().anyMatch(c -> c < 32)
                            || part.matches("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?"))
                        throw new IOException("Unsafe ZIP path: " + name);
                }
                if (!seen.add(relative.toLowerCase(Locale.ROOT))) throw new IOException("Duplicate ZIP path");
                Path target = root.resolve(relative).normalize();
                if (!target.startsWith(root)) throw new IOException("ZIP path escapes destination");
                if (entry.isDirectory()) { Files.createDirectories(target); continue; }
                Files.createDirectories(target.getParent());
                CRC32 crc = new CRC32();
                long length = 0;
                try (InputStream in = zip.getInputStream(entry);
                     OutputStream out = Files.newOutputStream(target, StandardOpenOption.CREATE_NEW)) {
                    byte[] buffer = new byte[64 * 1024];
                    for (int n; (n = in.read(buffer)) != -1;) {
                        total += n; length += n;
                        if (total > MAX_RESTORED_BYTES) throw new IOException("Restore size limit exceeded");
                        crc.update(buffer, 0, n);
                        out.write(buffer, 0, n);
                    }
                }
                if (length != entry.getSize() || crc.getValue() != entry.getCrc()) throw new IOException("Corrupt ZIP entry");
            }
        }
    }
}
