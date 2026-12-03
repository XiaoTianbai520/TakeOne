package com.toonflow.server.auth;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.springframework.stereotype.Component;

/** Argon2id PHC 散列。集成前生成的 PBKDF2 散列仅用于验证。 */
@Component
public class PasswordHasher {
    private static final int MEMORY_KIB = 19_456;
    private static final int ITERATIONS = 2;
    private static final int PARALLELISM = 1;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;
    private static final int LEGACY_ITERATIONS = 210_000;
    private static final String LEGACY_PREFIX = "pbkdf2-sha256";
    private static final String COST = "m=" + MEMORY_KIB + ",t=" + ITERATIONS + ",p=" + PARALLELISM;
    private static final SecureRandom RANDOM = new SecureRandom();

    public String hash(String password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        return "$argon2id$v=19$" + COST + "$" + encoder.encodeToString(salt)
                + "$" + encoder.encodeToString(derive(password, salt));
    }

    public boolean isLegacy(String stored) {
        return stored != null && stored.startsWith(LEGACY_PREFIX + "$");
    }

    public boolean matches(String password, String stored) {
        if (password == null || stored == null) return false;
        String[] parts = stored.split("\\$", -1);
        try {
            if (parts.length == 4 && LEGACY_PREFIX.equals(parts[0])
                    && Integer.toString(LEGACY_ITERATIONS).equals(parts[1])) {
                byte[] salt = Base64.getDecoder().decode(parts[2]);
                byte[] digest = Base64.getDecoder().decode(parts[3]);
                return salt.length == SALT_BYTES && digest.length == HASH_BYTES
                        && MessageDigest.isEqual(digest, deriveLegacy(password, salt));
            }
            if (parts.length != 6 || !parts[0].isEmpty() || !"argon2id".equals(parts[1])
                    || !"v=19".equals(parts[2]) || !COST.equals(parts[3])) return false;
            byte[] salt = Base64.getDecoder().decode(parts[4]);
            byte[] digest = Base64.getDecoder().decode(parts[5]);
            return salt.length == SALT_BYTES && digest.length == HASH_BYTES
                    && MessageDigest.isEqual(digest, derive(password, salt));
        } catch (IllegalArgumentException exception) {
            return false;
        }
    }

    /** 用户不存在时也执行一次与新散列等价的计算。 */
    public void burn(String password) {
        derive(password, new byte[SALT_BYTES]);
    }

    private byte[] derive(String password, byte[] salt) {
        Argon2BytesGenerator generator = new Argon2BytesGenerator();
        generator.init(new Argon2Parameters.Builder(Argon2Parameters.ARGON2_id)
                .withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(MEMORY_KIB).withIterations(ITERATIONS).withParallelism(PARALLELISM)
                .withSalt(salt).build());
        byte[] input = password.getBytes(StandardCharsets.UTF_8);
        byte[] digest = new byte[HASH_BYTES];
        try {
            generator.generateBytes(input, digest);
            return digest;
        } finally {
            Arrays.fill(input, (byte) 0);
        }
    }

    private byte[] deriveLegacy(String password, byte[] salt) {
        char[] input = password.toCharArray();
        PBEKeySpec spec = new PBEKeySpec(input, salt, LEGACY_ITERATIONS, HASH_BYTES * Byte.SIZE);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("旧密码哈希计算失败", exception);
        } finally {
            spec.clearPassword();
            Arrays.fill(input, '\0');
        }
    }
}
