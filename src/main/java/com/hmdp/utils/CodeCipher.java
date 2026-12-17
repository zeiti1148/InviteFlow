package com.hmdp.utils;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.security.*;
import java.util.*;

import javax.crypto.Cipher;
import javax.crypto.spec.*;

@Component
public class CodeCipher {
    private final byte[] key;
    private final SecureRandom random = new SecureRandom();

    public CodeCipher(@Value("${invite.code-key}") String key) {
        this.key = Base64.getDecoder().decode(key);
        if (this.key.length != 32) throw new IllegalArgumentException("Code key must be 32 bytes");
    }

    public String generate() {
        byte[] b = new byte[24];
        random.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public String digest(String s) {
        try {
            return Base64.getEncoder()
                    .encodeToString(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public String encrypt(String s) {
        try {
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(1, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
            byte[] body = c.doFinal(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] all = Arrays.copyOf(iv, iv.length + body.length);
            System.arraycopy(body, 0, all, 12, body.length);
            return Base64.getEncoder().encodeToString(all);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public String decrypt(String s) {
        try {
            byte[] all = Base64.getDecoder().decode(s);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(
                    2,
                    new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, Arrays.copyOf(all, 12)));
            return new String(
                    c.doFinal(Arrays.copyOfRange(all, 12, all.length)),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
