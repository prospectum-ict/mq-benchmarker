/*
 * Copyright 2026 Prospectum-ICT B.V.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nl.prospectumict.mqbenchmarker;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;

@Service
public class SecretCryptoService {

    private static final Logger log = LoggerFactory.getLogger(SecretCryptoService.class);
    private static final Logger auditLog = LoggerFactory.getLogger("SECURITY_AUDIT");
    private static final String PREFIX = "enc:v1:";
    private static final int GCM_IV_BYTES = 12;
    private static final int GCM_TAG_BITS = 128;
    private static final int PBKDF2_ITERATIONS = 210_000;

    private final SecureRandom secureRandom = new SecureRandom();
    private final boolean usingExternalMasterKey;
    private final SecretKey secretKey;

    public SecretCryptoService(
            @Value("${app.config.dir:${CONFIG_DIR:./data}}") String configDir,
            @Value("${app.master.key:${APP_MASTER_KEY:}}") String configuredMasterKey) {
        Path dataDir = Paths.get(configDir);
        this.usingExternalMasterKey = configuredMasterKey != null && !configuredMasterKey.isBlank();
        this.secretKey = initSecretKey(dataDir, configuredMasterKey);
    }

    public boolean isUsingExternalMasterKey() {
        return usingExternalMasterKey;
    }

    public String encrypt(String plaintext) {
        if (plaintext == null || plaintext.isEmpty()) {
            return "";
        }
        if (plaintext.startsWith(PREFIX)) {
            return plaintext;
        }
        try {
            byte[] iv = new byte[GCM_IV_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            byte[] combined = new byte[iv.length + cipherBytes.length];
            System.arraycopy(iv, 0, combined, 0, iv.length);
            System.arraycopy(cipherBytes, 0, combined, iv.length, cipherBytes.length);

            return PREFIX + Base64.getEncoder().encodeToString(combined);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt secret", e);
        }
    }

    public String decrypt(String storedValue) {
        if (storedValue == null || storedValue.isEmpty()) {
            return "";
        }
        if (!storedValue.startsWith(PREFIX)) {
            return storedValue;
        }
        try {
            byte[] combined = Base64.getDecoder().decode(storedValue.substring(PREFIX.length()));
            if (combined.length <= GCM_IV_BYTES) {
                throw new IllegalArgumentException("Truncated AES-GCM payload");
            }
            byte[] iv = new byte[GCM_IV_BYTES];
            byte[] cipherBytes = new byte[combined.length - GCM_IV_BYTES];
            System.arraycopy(combined, 0, iv, 0, GCM_IV_BYTES);
            System.arraycopy(combined, GCM_IV_BYTES, cipherBytes, 0, cipherBytes.length);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, secretKey, new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
        } catch (CredentialDecryptionException cde) {
            throw cde;
        } catch (Exception e) {
            log.error("Failed to decrypt stored credential (verify APP_MASTER_KEY or .master.key)");
            throw new CredentialDecryptionException(
                    "Unable to decrypt stored Auth Profile password. Verify that APP_MASTER_KEY matches "
                            + "the key used to encrypt benchmarker-config.json, or update the Auth Profile password.",
                    e);
        }
    }

    private SecretKey initSecretKey(Path dataDir, String configuredMasterKey) {
        try {
            Files.createDirectories(dataDir);
            if (configuredMasterKey != null && !configuredMasterKey.isBlank()) {
                byte[] salt = loadOrCreateSalt(dataDir.resolve(".master.salt"));
                PBEKeySpec spec = new PBEKeySpec(
                        configuredMasterKey.trim().toCharArray(), salt, PBKDF2_ITERATIONS, 256);
                SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
                byte[] keyBytes = factory.generateSecret(spec).getEncoded();
                spec.clearPassword();
                log.info("Using external APP_MASTER_KEY for configuration secret encryption");
                return new SecretKeySpec(keyBytes, "AES");
            }

            Path keyFile = dataDir.resolve(".master.key");
            SecretKey localKey;
            if (Files.exists(keyFile)) {
                byte[] rawKey = Base64.getDecoder().decode(Files.readString(keyFile, StandardCharsets.UTF_8).trim());
                localKey = new SecretKeySpec(rawKey, "AES");
            } else {
                KeyGenerator keyGen = KeyGenerator.getInstance("AES");
                keyGen.init(256, secureRandom);
                localKey = keyGen.generateKey();
                Files.writeString(
                        keyFile,
                        Base64.getEncoder().encodeToString(localKey.getEncoded()),
                        StandardCharsets.UTF_8);
                restrictPermissionsIfPosix(keyFile);
            }

            log.warn("APP_MASTER_KEY is not configured; using local key file {} stored on the same volume as "
                    + "benchmarker-config.json. Configure APP_MASTER_KEY via secrets management in shared environments.",
                    keyFile);
            String ts = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
            auditLog.warn("{\"timestamp\":\"{}\",\"event\":\"LOCAL_VOLUME_MASTER_KEY\",\"outcome\":\"WARNING\","
                    + "\"detail\":\"APP_MASTER_KEY not set; .master.key resides on the same data volume as encrypted configuration.\"}",
                    ts);
            return localKey;
        } catch (Exception e) {
            throw new IllegalStateException("Unable to initialize encryption key in " + dataDir, e);
        }
    }

    private byte[] loadOrCreateSalt(Path saltFile) throws Exception {
        if (Files.exists(saltFile)) {
            return Base64.getDecoder().decode(Files.readString(saltFile, StandardCharsets.UTF_8).trim());
        }
        byte[] salt = new byte[16];
        secureRandom.nextBytes(salt);
        Files.writeString(saltFile, Base64.getEncoder().encodeToString(salt), StandardCharsets.UTF_8);
        restrictPermissionsIfPosix(saltFile);
        return salt;
    }

    private void restrictPermissionsIfPosix(Path file) {
        try {
            if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
            }
        } catch (Exception ignored) {
        }
    }
}
