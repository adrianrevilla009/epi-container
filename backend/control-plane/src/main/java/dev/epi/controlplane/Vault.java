package dev.epi.controlplane;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Secrets that are entered in Epi, each for one workspace or for all. The database holds them encrypted
 * (AES-GCM), with a key that is kept elsewhere: a file that only you can read, or on AWS a secret in
 * Secrets Manager. A value goes in and is never shown again.
 */
@Component
class Vault {

    private static final Pattern NAME = Pattern.compile("[A-Z_][A-Z0-9_]{0,99}");
    private static final int MAX_VALUE = 16 << 10;
    private static final int NONCE = 12;

    record Entry(String name, Instant updatedAt) {}

    private final JdbcClient db;
    private final Path keyFile;
    private final String keyVariable;
    private final SecureRandom random = new SecureRandom();

    Vault(JdbcClient db, @Value("${epi.vault-key-file}") Path keyFile) {
        this.db = db;
        this.keyFile = keyFile;
        this.keyVariable = System.getenv("EPI_VAULT_KEY");
    }

    /** @param workspace null for the secrets that are for all */
    List<Entry> list(UUID workspace) {
        return db.sql("select name, updated_at from vault_secrets where workspace_id is not distinct from ? order by name")
                .param(workspace)
                .query((row, n) -> new Entry(row.getString("name"), row.getTimestamp("updated_at").toInstant()))
                .list();
    }

    void put(UUID workspace, String name, String value) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new BadRequestException("A secret's name has capital letters, digits and '_', and starts with no digit");
        }
        String clean = value == null ? "" : value.strip();
        // A line break can't be part of a request's header, which is where a secret goes.
        if (clean.isEmpty() || clean.length() > MAX_VALUE || clean.lines().count() > 1) {
            throw new BadRequestException("A secret's value is one line of up to " + MAX_VALUE + " characters");
        }
        byte[] nonce = new byte[NONCE];
        random.nextBytes(nonce);
        byte[] encrypted = crypt(Cipher.ENCRYPT_MODE, workspace, name, nonce, clean.getBytes(StandardCharsets.UTF_8));
        byte[] sealed = Arrays.copyOf(nonce, NONCE + encrypted.length);
        System.arraycopy(encrypted, 0, sealed, NONCE, encrypted.length);
        db.sql("""
                insert into vault_secrets (workspace_id, name, sealed) values (?, ?, ?)
                on conflict (workspace_id, name) do update set sealed = excluded.sealed, updated_at = now()
                """)
                .params(workspace, name, sealed)
                .update();
    }

    void delete(UUID workspace, String name) {
        db.sql("delete from vault_secrets where workspace_id is not distinct from ? and name = ?")
                .params(workspace, name)
                .update();
    }

    /** @return the workspace's own value, or else the one for all */
    Optional<String> find(UUID workspace, String name) {
        return db.sql("""
                select workspace_id, name, sealed from vault_secrets
                 where name = ? and (workspace_id is null or workspace_id = ?)
                 order by workspace_id nulls last limit 1
                """)
                .params(name, workspace)
                .query((row, n) -> open(row.getObject("workspace_id", UUID.class), row.getString("name"), row.getBytes("sealed")))
                .optional();
    }

    /** Every value that a run of the workspace could be given. */
    List<String> values(UUID workspace) {
        return new ArrayList<>(db.sql("""
                select workspace_id, name, sealed from vault_secrets where workspace_id is null or workspace_id = ?
                """)
                .param(workspace)
                .query((row, n) -> open(row.getObject("workspace_id", UUID.class), row.getString("name"), row.getBytes("sealed")))
                .list());
    }

    private String open(UUID workspace, String name, byte[] sealed) {
        byte[] value = crypt(Cipher.DECRYPT_MODE, workspace, name, Arrays.copyOf(sealed, NONCE),
                Arrays.copyOfRange(sealed, NONCE, sealed.length));
        return new String(value, StandardCharsets.UTF_8);
    }

    /** The workspace and the name are checked too, so that a value can't be moved to another row. */
    private byte[] crypt(int mode, UUID workspace, String name, byte[] nonce, byte[] data) {
        try {
            byte[] key = MessageDigest.getInstance("SHA-256").digest(key().getBytes(StandardCharsets.UTF_8));
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
            cipher.updateAAD((workspace + "/" + name).getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("The secret " + name + " can't be read. Was the vault's key changed?", e);
        }
    }

    /** Random text with far more in it than a password, so hashing it once makes a good key. */
    private synchronized String key() {
        if (keyVariable != null && !keyVariable.isBlank()) {
            return keyVariable.strip();
        }
        try {
            if (Files.notExists(keyFile)) {
                byte[] bytes = new byte[32];
                random.nextBytes(bytes);
                try {
                    Files.createFile(keyFile, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                    Files.writeString(keyFile, HexFormat.of().formatHex(bytes), StandardOpenOption.WRITE);
                } catch (FileAlreadyExistsException made) {
                    // by someone else in the meantime
                }
            }
            String key = Files.readString(keyFile).strip();
            if (key.length() < 32) {
                throw new IllegalStateException("The vault's key in " + keyFile + " is too short");
            }
            return key;
        } catch (IOException e) {
            throw new IllegalStateException("The vault's key can't be read from " + keyFile, e);
        }
    }
}
