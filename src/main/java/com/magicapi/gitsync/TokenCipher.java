package com.magicapi.gitsync;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

/**
 * 凭证令牌加解密工具
 * <p>
 * 算法：AES/GCM/NoPadding，密钥由配置的 token-encrypt-key 经 SHA-256 派生（32 字节），
 * 每次加密随机生成 12 字节 IV，密文格式为 {@code enc:v1:<Base64(IV + 密文与认证标签)>}。
 * 不带 {@code enc:v1:} 前缀的值按明文处理（兼容存量明文令牌）。
 * <p>
 * 命令行用法（生成/校验加密令牌）：
 * <pre>
 * java -cp magic-api-git-sync-starter.jar com.magicapi.gitsync.TokenCipher encrypt &lt;明文令牌&gt; &lt;密钥&gt;
 * java -cp magic-api-git-sync-starter.jar com.magicapi.gitsync.TokenCipher decrypt &lt;密文令牌&gt; &lt;密钥&gt;
 * </pre>
 */
public final class TokenCipher {

    /** 密文前缀 */
    public static final String PREFIX = "enc:v1:";

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private static final int IV_LENGTH = 12;

    private static final int TAG_BITS = 128;

    private static final SecureRandom RANDOM = new SecureRandom();

    private TokenCipher() {
    }

    /** 是否为本工具生成的加密格式 */
    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX);
    }

    /**
     * 加密令牌，返回带 enc:v1: 前缀的密文
     */
    public static String encrypt(String plainText, String secretKey) {
        if (plainText == null) {
            return null;
        }
        if (secretKey == null || secretKey.isEmpty()) {
            throw new IllegalArgumentException("未配置令牌加密密钥");
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(sha256(secretKey), "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            byte[] cipherBytes = cipher.doFinal(plainText.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[iv.length + cipherBytes.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(cipherBytes, 0, out, iv.length, cipherBytes.length);
            return PREFIX + Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("令牌加密失败: " + e.getMessage(), e);
        }
    }

    /**
     * 解密令牌；不带 enc:v1: 前缀时按明文原样返回。
     * 密文解密失败（密钥错误/未配置密钥）时抛出异常，由调用方按凭证无效处理。
     */
    public static String decrypt(String value, String secretKey) {
        if (value == null) {
            return null;
        }
        if (!isEncrypted(value)) {
            return value;
        }
        if (secretKey == null || secretKey.isEmpty()) {
            throw new IllegalStateException("令牌为加密存储但未配置解密密钥");
        }
        try {
            byte[] data = Base64.getDecoder().decode(value.substring(PREFIX.length()));
            if (data.length <= IV_LENGTH) {
                throw new IllegalArgumentException("密文长度非法");
            }
            byte[] iv = Arrays.copyOfRange(data, 0, IV_LENGTH);
            byte[] cipherBytes = Arrays.copyOfRange(data, IV_LENGTH, data.length);
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(sha256(secretKey), "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            return new String(cipher.doFinal(cipherBytes), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("令牌解密失败: " + e.getMessage(), e);
        }
    }

    private static byte[] sha256(String key) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return digest.digest(key.getBytes(StandardCharsets.UTF_8));
    }

    public static void main(String[] args) {
        if (args == null || args.length < 3) {
            System.out.println("用法:");
            System.out.println("  encrypt <明文令牌> <密钥>");
            System.out.println("  decrypt <密文令牌> <密钥>");
            return;
        }
        String command = args[0];
        String value = args[1];
        String key = args[2];
        if ("encrypt".equalsIgnoreCase(command)) {
            System.out.println(encrypt(value, key));
        } else if ("decrypt".equalsIgnoreCase(command)) {
            System.out.println(decrypt(value, key));
        } else {
            System.err.println("不支持的子命令: " + command);
        }
    }
}
