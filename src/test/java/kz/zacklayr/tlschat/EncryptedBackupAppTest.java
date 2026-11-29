package kz.zacklayr.tlschat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import java.util.zip.*;
import static org.junit.jupiter.api.Assertions.*;

class EncryptedBackupAppTest {
    @TempDir Path temp;
    private final byte[] key = new byte[32];

    @Test void roundTripDatabaseAndLocalAttachments() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Files.writeString(source.resolve("tls-chat.db"), "database");
        Files.createDirectories(source.resolve("uploads/empty"));
        Files.createDirectories(source.resolve("photos"));
        byte[] bytes = new byte[256];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte)i;
        Files.write(source.resolve("uploads/report.bin"), bytes);
        Files.writeString(source.resolve("photos/photo.jpg"), "photo");
        Path backup = EncryptedBackupApp.createBackup(source, temp.resolve("backups"), key);
        assertEquals("TLSCHAT1", new String(Files.readAllBytes(backup), 0, 8, StandardCharsets.US_ASCII));
        Path restored = EncryptedBackupApp.restoreBackup(backup, temp.resolve("restored"), key);
        assertEquals("database", Files.readString(restored.resolve("tls-chat.db")));
        assertArrayEquals(bytes, Files.readAllBytes(restored.resolve("uploads/report.bin")));
        assertEquals("photo", Files.readString(restored.resolve("photos/photo.jpg")));
        assertTrue(Files.isDirectory(restored.resolve("uploads/empty")));
        assertNoStaging();
    }

    @Test void postgresBundleIncludesAttachmentsAndExcludesSqlite() throws Exception {
        Path source = Files.createDirectory(temp.resolve("source"));
        Files.writeString(source.resolve("tls-chat.db"), "stale sqlite");
        Files.createDirectories(source.resolve("uploads"));
        Files.createDirectories(source.resolve("photos"));
        Files.writeString(source.resolve("uploads/a"), "upload");
        Files.writeString(source.resolve("photos/a"), "photo");
        byte[] dump = {0, (byte)255, 13, 10, 0, (byte)128};
        Path dumpFile = Files.write(temp.resolve("dump"), dump);
        Path backup = EncryptedBackupApp.createBackup(source, temp.resolve("backups"), key, dumpFile);
        Path restored = EncryptedBackupApp.restoreBackup(backup, temp.resolve("restored"), key);
        assertArrayEquals(dump, Files.readAllBytes(restored.resolve("postgres.dump")));
        assertFalse(Files.exists(restored.resolve("tls-chat.db")));
        assertEquals("upload", Files.readString(restored.resolve("uploads/a")));
        assertEquals("photo", Files.readString(restored.resolve("photos/a")));
    }

    @Test void wrongKeyDoesNotPublishAnything() throws Exception {
        Path backup = encrypted(zip("uploads/a"));
        byte[] wrongKey = new byte[32];
        wrongKey[0] = 1;
        assertThrows(javax.crypto.AEADBadTagException.class,
                () -> EncryptedBackupApp.restoreBackup(backup, temp.resolve("restored"), wrongKey));
        assertFalse(Files.exists(temp.resolve("restored")));
        assertNoStaging();
    }

    @ParameterizedTest @ValueSource(ints = {0, 8, 20, -1})
    void tamperingDoesNotPublishAnything(int offset) throws Exception {
        Path backup = encrypted(zip("uploads/a"));
        byte[] data = Files.readAllBytes(backup);
        data[offset < 0 ? data.length - 1 : offset] ^= 1;
        Files.write(backup, data);
        assertRejected(backup);
    }

    @Test void truncatedCiphertextIsRejected() throws Exception {
        Path backup = encrypted(zip("uploads/a"));
        byte[] data = Files.readAllBytes(backup);
        Files.write(backup, Arrays.copyOf(data, data.length - 8));
        assertRejected(backup);
    }

    @ParameterizedTest @ValueSource(strings = {"../escape", "uploads/../../escape", "/absolute", "C:/escape",
            "uploads\\..\\escape", "uploads/a:stream", "uploads/../escape", "uploads/CON", "uploads/a.", "uploads//a"})
    void authenticatedTraversalAndWindowsAliasesAreRejected(String name) throws Exception {
        assertRejected(encrypted(zip("safe-first", name)));
        assertFalse(Files.exists(temp.resolve("escape")));
    }

    @Test void existingDestinationIsNeverOverwritten() throws Exception {
        Path backup = encrypted(zip("important"));
        Path destination = Files.createDirectory(temp.resolve("restored"));
        assertThrows(Exception.class, () -> EncryptedBackupApp.restoreBackup(backup, destination, key));
        Files.writeString(destination.resolve("important"), "keep");
        assertThrows(Exception.class, () -> EncryptedBackupApp.restoreBackup(backup, destination, key));
        assertEquals("keep", Files.readString(destination.resolve("important")));
    }

    @Test void unixSymlinkMetadataIsRejected() throws Exception {
        byte[] zip = zip("uploads/link");
        for (int i = 0; i < zip.length - 46; i++) {
            if (zip[i] == 0x50 && zip[i+1] == 0x4b && zip[i+2] == 1 && zip[i+3] == 2) {
                zip[i+5] = 3; // Unix creator
                int mode = 0120777;
                zip[i+40] = (byte) mode;
                zip[i+41] = (byte) (mode >>> 8);
            }
        }
        assertRejected(encrypted(zip));
    }

    @Test void caseCollisionsAndFileDirectoryConflictsAreRejected() throws Exception {
        assertRejected(encrypted(zip("uploads/A", "uploads/a")));
        assertRejected(encrypted(zip("uploads", "uploads/a")));
    }

    @Test void rawStdinPayloadIsNotMistakenForZip() throws Exception {
        assertRejected(encrypted("SQL dump".getBytes(StandardCharsets.UTF_8)));
    }

    @Test void sqliteWalRequiresCheckpoint() throws Exception {
        Files.writeString(temp.resolve("tls-chat.db-wal"), "active");
        assertThrows(Exception.class, () -> EncryptedBackupApp.createBackup(temp, temp.resolve("backups"), key));
        try (var files = Files.list(temp.resolve("backups"))) { assertEquals(0, files.count()); }
    }

    private void assertRejected(Path backup) throws Exception {
        assertThrows(Exception.class, () -> EncryptedBackupApp.restoreBackup(backup, temp.resolve("restored"), key));
        assertFalse(Files.exists(temp.resolve("restored")));
        assertNoStaging();
    }
    private void assertNoStaging() throws Exception {
        try (var files = Files.list(temp)) {
            assertFalse(files.anyMatch(p -> p.getFileName().toString().startsWith(".restore-")));
        }
    }
    private byte[] zip(String... names) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : names) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write("content".getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
    private Path encrypted(byte[] plaintext) throws Exception {
        byte[] nonce = new byte[12];
        new java.security.SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        bytes.write("TLSCHAT1".getBytes(StandardCharsets.US_ASCII));
        bytes.write(nonce);
        bytes.write(cipher.doFinal(plaintext));
        return Files.write(temp.resolve("test.enc"), bytes.toByteArray());
    }
}
