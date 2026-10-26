package dev.loyalty.platform.customer;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import dev.loyalty.platform.identity.domain.AesGcm;

public final class PhoneSealer {

    private final byte[] encKey;
    private final byte[] macKey;

    public PhoneSealer(CustomerProperties properties) {
        byte[] master = decode(properties.getPhoneKey());
        this.encKey = master == null ? null : hmac(master, "phone-enc-v1");
        this.macKey = master == null ? null : hmac(master, "phone-mac-v1");
    }

    public boolean ready() {
        return encKey != null && macKey != null;
    }

    public byte[] lookup(String e164) {
        return hmac(macKey, "lookup|" + e164);
    }

    public byte[] encrypt(String e164) {
        return AesGcm.encrypt(encKey, e164.getBytes(StandardCharsets.UTF_8));
    }

    public byte[] ipHmac(String ip) {
        String value = ip == null || ip.isBlank() ? "unknown" : ip;
        return hmac(macKey, "recovery-ip|" + value);
    }

    private static byte[] decode(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(key.trim());
            return decoded.length == 32 ? decoded : null;
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static byte[] hmac(byte[] key, String label) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(label.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException("Phone protection is unavailable");
        }
    }
}
