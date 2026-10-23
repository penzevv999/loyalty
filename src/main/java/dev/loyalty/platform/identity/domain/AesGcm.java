package dev.loyalty.platform.identity.domain;

import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public final class AesGcm {

    private static final SecureRandom RANDOM = new SecureRandom();

    private AesGcm() {
    }

    public static byte[] encrypt(byte[] key, byte[] plaintext) {
        try {
            byte[] iv = new byte[12];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] encrypted = cipher.doFinal(plaintext);
            byte[] out = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(encrypted, 0, out, iv.length, encrypted.length);
            return out;
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("Encryption is unavailable");
        }
    }

    public static byte[] decrypt(byte[] key, byte[] envelope) {
        try {
            if (envelope == null || envelope.length < 29) {
                throw new IllegalStateException("Encryption is unavailable");
            }
            byte[] iv = java.util.Arrays.copyOfRange(envelope, 0, 12);
            byte[] encrypted = java.util.Arrays.copyOfRange(envelope, 12, envelope.length);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            return cipher.doFinal(encrypted);
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("Encryption is unavailable");
        }
    }
}
