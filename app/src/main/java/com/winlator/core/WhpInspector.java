package com.winlator.core;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.util.Log;

import com.winlator.xenvironment.RootFS;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * .whp 文件识别。同一后缀对应两种内容完全不同的包：
 * - 容器导出包：zstd-tar，顶层 xuser-<id>/，新版本头部带 zstd skippable frame 元数据
 * - 组件包：zstd-tar 或 xz-tar，wine/proton 解压进 installed-wine，其余按 tzst 存 installed_components
 * 判别只读文件头（带元数据的容器包 8 字节即可），只有无元数据的 zstd 包才解压 tar 首个条目。
 */
public abstract class WhpInspector {
    private static final String TAG = "WhpInspector";

    public enum Kind {CONTAINER, COMPONENT, UNKNOWN}

    // zstd skippable frame magic 区间(与 TarCompressorUtils 保持一致)
    private static final int SKIPPABLE_MAGIC_MIN = 0x184D2A50;
    private static final int SKIPPABLE_MAGIC_MAX = 0x184D2A5F;
    // zstd frame magic 0xFD2FB528(小端读为 0x28B52FFD)
    private static final int ZSTD_MAGIC = 0xFD2FB528;

    public static Kind detect(Context context, Uri uri) {
        byte[] head = readHead(context, uri, 8);
        if (head == null || head.length < 4) return Kind.UNKNOWN;

        int magic = le32(head, 0);
        if (magic >= SKIPPABLE_MAGIC_MIN && magic <= SKIPPABLE_MAGIC_MAX) return Kind.CONTAINER;
        // 容器导出固定 zstd，xz 只可能是组件包
        if (isXz(head)) return Kind.COMPONENT;
        if (magic == ZSTD_MAGIC) {
            // 组件包与容器包都是 tar.zst,靠顶层条目区分;读不出 tar 说明根本不是有效包
            String first = peekFirstEntry(context, uri);
            if (first == null) return Kind.UNKNOWN;
            return first.startsWith(RootFS.USER+"-") ? Kind.CONTAINER : Kind.COMPONENT;
        }
        return Kind.UNKNOWN;
    }

    public static TarCompressorUtils.Type detectCompression(Context context, Uri uri) {
        byte[] head = readHead(context, uri, 6);
        if (head == null) return null;
        if (isXz(head)) return TarCompressorUtils.Type.XZ;
        if (head.length >= 4 && le32(head, 0) == ZSTD_MAGIC) return TarCompressorUtils.Type.ZSTD;
        return null;
    }

    // 解压 tar 首个有效条目名(跳过 "./" 与根目录条目);失败返回 null
    private static String peekFirstEntry(Context context, Uri uri) {
        try (InputStream raw = openStream(context, uri)) {
            if (raw == null) return null;
            try (TarArchiveInputStream tar = new TarArchiveInputStream(new ZstdCompressorInputStream(raw))) {
                TarArchiveEntry entry;
                while ((entry = tar.getNextEntry()) != null) {
                    String name = normalizeEntryName(entry.getName());
                    if (name != null) return name;
                }
            }
        }
        catch (Exception e) {
            Log.d(TAG, "peekFirstEntry failed: "+e);
        }
        return null;
    }

    public static String displayName(Context context, Uri uri) {
        if (uri == null) return null;
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) {
                    String name = cursor.getString(0);
                    if (name != null && !name.trim().isEmpty()) return name.trim();
                }
            }
            catch (Exception e) {
                Log.d(TAG, "displayName query failed: "+e);
            }
        }
        String path = uri.getPath();
        if (path != null) {
            int index = path.lastIndexOf('/');
            if (index >= 0 && index+1 < path.length()) return path.substring(index+1);
        }
        return null;
    }

    public static long size(Context context, Uri uri) {
        if (uri == null) return -1;
        if ("content".equals(uri.getScheme())) {
            try (Cursor cursor = context.getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                if (cursor != null && cursor.moveToFirst() && !cursor.isNull(0)) return cursor.getLong(0);
            }
            catch (Exception e) {
                Log.d(TAG, "size query failed: "+e);
            }
        }
        File file = resolveLocalFile(context, uri);
        return file != null ? file.length() : -1;
    }

    /**
     * 尽量把 URI 还原成本地绝对路径,避免 GB 级备份包复制一份。
     * 只处理 file:// 与 documents provider 的 "primary:相对路径";其余返回 null 由调用方复制。
     */
    public static File resolveLocalFile(Context context, Uri uri) {
        if (uri == null) return null;
        try {
            if ("file".equals(uri.getScheme())) {
                String path = uri.getPath();
                if (path == null) return null;
                File file = new File(path);
                // 新安装尚未授予存储权限时 isFile() 可能为 true 但读不到,交给调用方复制
                return file.isFile() && file.canRead() ? file : null;
            }
            // 部分第三方 provider 直接把真实路径塞进 URI path(如 MT 管理器),能读就免掉一次全量复制
            String uriPath = uri.getPath();
            if (uriPath != null && (uriPath.startsWith("/storage/") || uriPath.startsWith("/sdcard/"))) {
                File directFile = new File(uriPath);
                if (directFile.isFile() && directFile.canRead()) return directFile;
            }
            if (!DocumentsContract.isDocumentUri(context, uri)) return null;
            String documentId = DocumentsContract.getDocumentId(uri);
            if (documentId == null) return null;
            int separator = documentId.indexOf(':');
            if (separator <= 0 || separator+1 >= documentId.length()) return null;

            String volume = documentId.substring(0, separator);
            String relativePath = documentId.substring(separator+1);
            File root;
            if (volume.equalsIgnoreCase("primary")) {
                root = Environment.getExternalStorageDirectory();
            }
            else {
                // 可移动存储卷的 documentId 就是卷 UUID,挂载点固定为 /storage/<uuid>
                root = new File("/storage/"+volume);
            }
            File file = new File(root, relativePath);
            return file.isFile() && file.canRead() ? file : null;
        }
        catch (Exception e) {
            Log.d(TAG, "resolveLocalFile failed: "+e);
            return null;
        }
    }

    public static boolean isWhpName(String fileName) {
        return fileName != null && fileName.toLowerCase(java.util.Locale.ENGLISH).endsWith(".whp");
    }

    public static InputStream openStream(Context context, Uri uri) throws IOException {
        if (uri == null) return null;
        if ("file".equals(uri.getScheme())) {
            String path = uri.getPath();
            if (path == null) return null;
            File file = new File(path);
            if (!file.isFile()) return null;
            return new BufferedInputStream(new FileInputStream(file), StreamUtils.BUFFER_SIZE);
        }
        InputStream inStream = context.getContentResolver().openInputStream(uri);
        return inStream != null ? new BufferedInputStream(inStream, StreamUtils.BUFFER_SIZE) : null;
    }

    private static byte[] readHead(Context context, Uri uri, int size) {
        try (InputStream inStream = openStream(context, uri)) {
            if (inStream == null) return null;
            byte[] buffer = new byte[size];
            int offset = 0;
            while (offset < size) {
                int read = inStream.read(buffer, offset, size-offset);
                if (read < 0) break;
                offset += read;
            }
            if (offset == 0) return null;
            if (offset == size) return buffer;
            byte[] result = new byte[offset];
            System.arraycopy(buffer, 0, result, 0, offset);
            return result;
        }
        catch (Exception e) {
            Log.d(TAG, "readHead failed: "+e);
            return null;
        }
    }

    private static boolean isXz(byte[] head) {
        return head.length >= 6 && (head[0] & 0xFF) == 0xFD && head[1] == '7' && head[2] == 'z'
                && head[3] == 'X' && head[4] == 'Z' && head[5] == 0;
    }

    private static int le32(byte[] buffer, int offset) {
        return (buffer[offset] & 0xFF) | ((buffer[offset+1] & 0xFF) << 8)
                | ((buffer[offset+2] & 0xFF) << 16) | ((buffer[offset+3] & 0xFF) << 24);
    }

    private static String normalizeEntryName(String name) {
        if (name == null) return null;
        name = name.trim();
        while (name.startsWith("./")) name = name.substring(2);
        if (name.startsWith("/")) name = name.substring(1);
        if (name.isEmpty() || name.equals(".")) return null;
        return name;
    }
}
