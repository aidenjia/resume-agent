package com.resumeagent.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

final class ModelKeyFile {

    private static final int KEY_SIZE = 32;
    private static final int NONCE_SIZE = 12;
    private static final int TAG_SIZE = 128;

    private final SecureRandom random = new SecureRandom();
    private final Path file;

    ModelKeyFile(Path dataDirectory) {
        this.file = dataDirectory.toAbsolutePath().resolve("app/model-settings.key");
    }

    byte[] encrypt(String endpoint, String apiKey) throws IOException, GeneralSecurityException {
        var nonce = new byte[NONCE_SIZE];
        random.nextBytes(nonce);
        var encrypted =
                cipher(Cipher.ENCRYPT_MODE, nonce, endpoint, true)
                        .doFinal(apiKey.getBytes(StandardCharsets.UTF_8));
        byte[] result = Arrays.copyOf(nonce, NONCE_SIZE + encrypted.length);
        System.arraycopy(encrypted, 0, result, NONCE_SIZE, encrypted.length);
        return result;
    }

    String decrypt(String endpoint, byte[] encrypted) throws IOException, GeneralSecurityException {
        if (encrypted.length <= NONCE_SIZE + TAG_SIZE / Byte.SIZE) {
            throw new GeneralSecurityException("Invalid encrypted model credential");
        }
        var cipher =
                cipher(Cipher.DECRYPT_MODE, Arrays.copyOf(encrypted, NONCE_SIZE), endpoint, false);
        return new String(
                cipher.doFinal(encrypted, NONCE_SIZE, encrypted.length - NONCE_SIZE),
                StandardCharsets.UTF_8);
    }

    private Cipher cipher(int mode, byte[] nonce, String endpoint, boolean createKey)
            throws IOException, GeneralSecurityException {
        if (createKey
                && (Files.notExists(file, LinkOption.NOFOLLOW_LINKS)
                        || (Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                                && Files.size(file) != KEY_SIZE))) {
            create();
        }
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != KEY_SIZE) {
            throw new IOException("Invalid local model key file");
        }
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(
                mode,
                new SecretKeySpec(Files.readAllBytes(file), "AES"),
                new GCMParameterSpec(TAG_SIZE, nonce));
        cipher.updateAAD(endpoint.getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private void create() throws IOException {
        Path directory = Files.createDirectories(file.getParent());
        Path temporaryFile =
                Files.getFileStore(directory).supportsFileAttributeView("posix")
                        ? Files.createTempFile(
                                directory,
                                ".model-key-",
                                ".tmp",
                                PosixFilePermissions.asFileAttribute(
                                        PosixFilePermissions.fromString("rw-------")))
                        : Files.createTempFile(directory, ".model-key-", ".tmp");
        try {
            var key = new byte[KEY_SIZE];
            random.nextBytes(key);
            Files.write(temporaryFile, key, StandardOpenOption.WRITE, StandardOpenOption.SYNC);
            Files.move(
                    temporaryFile,
                    file,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporaryFile);
        }
    }
}
