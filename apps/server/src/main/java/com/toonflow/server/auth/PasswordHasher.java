package com.toonflow.server.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import org.bouncycastle.crypto.generators.Argon2BytesGenerator;
import org.bouncycastle.crypto.params.Argon2Parameters;
import org.springframework.stereotype.Component;

/** Argon2id PHC 散列。 */
@Component
public class PasswordHasher {
    private static final int MEMORY_KIB = 19_456;
    private static final int ITERATIONS = 2;
    private static final int PARALLELISM = 1;
    private static final int SALT_BYTES = 16;
    private static final int HASH_BYTES = 32;
    private static final String COST = "m=" + MEMORY_KIB + ",t=" + ITERATIONS + ",p=" + PARALLELISM;
    private static final SecureRandom RANDOM = new SecureRandom();

    public String hash(String password) {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        Base64.Encoder encoder = Base64.getEncoder().withoutPadding();
        return "$argon2id$v=19$" + COST + "$" + encoder.encodeToString(salt)
                + "$" + encoder.encodeToString(derive(password, salt));
    }

    public boolean matches(String password, String stored) {
        if (password == null || stored == null) return false;
        String[] parts = stored.split("\\$", -1);
        try {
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
}
