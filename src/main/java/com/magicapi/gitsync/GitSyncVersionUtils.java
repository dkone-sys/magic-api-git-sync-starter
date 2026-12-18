package com.magicapi.gitsync;

import org.ssssssss.magicapi.core.model.ApiInfo;
import org.ssssssss.magicapi.core.model.MagicEntity;

/**
 * 接口内容版本哈希工具（用于保存冲突检测）
 * <p>
 * 采用 FNV-1a 32 位哈希，对接口 id、name、path、method、script 五个字段按固定顺序计算，
 * 字段之间插入 0x01 分隔符。字符按 UTF-16 code unit 的低字节、高字节依次参与计算，
 * 与服务端 / 前端（注入脚本）保持逐比特一致的实现，避免中文在不同编码路径下产生差异。
 * <p>
 * 前端 JS 对应实现：magic-git-sync-editor.js 中的 versionOfEntity（不要单独修改一端）。
 */
public final class GitSyncVersionUtils {

    private static final long FNV_OFFSET_BASIS = 0x811c9dc5L;

    private static final long FNV_PRIME = 0x01000193L;

    private static final long MASK = 0xFFFFFFFFL;

    private GitSyncVersionUtils() {
    }

    /**
     * 计算接口实体版本号（8 位十六进制字符串）
     */
    public static String versionOf(MagicEntity entity) {
        if (entity == null) {
            return "";
        }
        String path = entity instanceof ApiInfo ? ((ApiInfo) entity).getPath() : null;
        String method = entity instanceof ApiInfo ? ((ApiInfo) entity).getMethod() : null;
        return version(entity.getId(), entity.getName(), path, method, entity.getScript());
    }

    /**
     * 计算版本号（与前端 versionOfEntity 算法一致）
     */
    public static String version(String id, String name, String path, String method, String script) {
        long hash = FNV_OFFSET_BASIS;
        hash = fnvString(hash, id);
        hash = fnvByte(hash, 0x01);
        hash = fnvString(hash, name);
        hash = fnvByte(hash, 0x01);
        hash = fnvString(hash, path);
        hash = fnvByte(hash, 0x01);
        hash = fnvString(hash, method);
        hash = fnvByte(hash, 0x01);
        hash = fnvString(hash, script);
        return String.format("%08x", hash & MASK);
    }

    private static long fnvString(long hash, String value) {
        if (value == null) {
            return hash;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            hash = fnvByte(hash, c & 0xFF);
            hash = fnvByte(hash, (c >>> 8) & 0xFF);
        }
        return hash;
    }

    private static long fnvByte(long hash, int b) {
        hash ^= (b & 0xFF);
        return (hash * FNV_PRIME) & MASK;
    }
}
