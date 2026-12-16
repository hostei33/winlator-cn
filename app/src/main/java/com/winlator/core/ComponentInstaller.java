package com.winlator.core;

import android.app.Activity;
import android.content.Context;
import android.net.Uri;
import android.util.Log;

import com.winlator.R;
import com.winlator.xenvironment.RootFS;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * .whp 组件包安装。wine/proton 解压进 rootfs/opt/installed-wine,
 * 其余组件必须是 zstd-tar,按 installed_components/<category>/<category>-<identifier>.tzst 落盘。
 * 命名规则与 GeneralComponents.getSource() 对应,缺前缀会导致组件列表里能选但实际取不到文件。
 */
public abstract class ComponentInstaller {
    public static final String[] CATEGORIES = {"dxvk", "box64", "turnip", "virgl", "vkd3d", "wine", "proton"};
    private static final String TZST_EXTENSION = ".tzst";
    private static final String TEMP_EXTENSION = ".tmp";

    public static class InstallException extends Exception {
        public InstallException(String message) {
            super(message);
        }
    }

    public static boolean isWineOrProton(String category) {
        return category != null && (category.equalsIgnoreCase("wine") || category.equalsIgnoreCase("proton"));
    }

    public static String detectCategory(String fileName) {
        if (fileName == null) return null;
        String lower = fileName.toLowerCase(Locale.ENGLISH);
        for (String category : CATEGORIES) {
            if (lower.contains(category)) return category;
        }
        return null;
    }

    // 去掉 .whp 后缀并补齐 "<category>-" 前缀,保证 GeneralComponents 能按 identifier 反查到文件
    private static String normalizeBaseName(String category, String fileName) {
        String baseName = fileName != null ? fileName : "";
        int dot = baseName.lastIndexOf('.');
        if (dot > 0) baseName = baseName.substring(0, dot);
        baseName = baseName.trim();
        if (baseName.isEmpty()) baseName = "package";
        // 文件名来自 provider,可能含路径分隔符或 ..,净化后再落盘,避免越出组件目录
        baseName = baseName.replace('/', '_').replace('\\', '_');
        while (baseName.contains("..")) baseName = baseName.replace("..", "_");
        if (!baseName.toLowerCase(Locale.ENGLISH).startsWith(category+"-")) baseName = category+"-"+baseName;
        return baseName;
    }

    public static File getComponentDir(Context context, String category) {
        return new File(context.getFilesDir(), "installed_components/"+category);
    }

    private static File getWineDir(Context context) {
        return new File(context.getFilesDir(), "rootfs/opt/installed-wine");
    }

    // 非 wine 组件的目标文件;wine/proton 是目录形式,无单一目标文件,返回 null
    public static File getTargetFile(Context context, String category, String fileName) {
        if (category == null || isWineOrProton(category)) return null;
        return new File(getComponentDir(context, category), normalizeBaseName(category, fileName)+TZST_EXTENSION);
    }

    private static final String TAG = "ComponentInstaller";
    // 组件页与外部导入是两条独立入口,可能同时写 installed_components / installed-wine,串行化避免文件交错
    private static final Object INSTALL_LOCK = new Object();

    /**
     * 带进度框的组件安装,供"外部打开导入"的两条路径复用。
     * 安装过程拿不到进度,统一用转圈;成功后回调 onSuccess(UI 线程)。
     */
    public static void installWithProgress(final Activity activity, final Uri uri, final String name, final String category, final Runnable onSuccess) {
        installWithProgress(activity, uri, name, category, onSuccess, null);
    }

    public static void installWithProgress(final Activity activity, final Uri uri, final String name, final String category, final Runnable onSuccess, final Runnable onFailure) {
        final DownloadProgressDialog dialog = new DownloadProgressDialog(activity);
        dialog.showIndeterminate(R.string.whp_import_installing);
        new Thread(() -> {
            try {
                install(activity, uri, name, category);
                activity.runOnUiThread(() -> {
                    dialog.close();
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    AppUtils.showToast(activity, R.string.whp_import_success);
                    if (onSuccess != null) onSuccess.run();
                });
            }
            catch (Exception e) {
                Log.e(TAG, "component install failed", e);
                activity.runOnUiThread(() -> {
                    dialog.close();
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    AppUtils.showToast(activity, activity.getString(R.string.whp_import_failed, String.valueOf(e.getMessage())));
                    if (onFailure != null) onFailure.run();
                });
            }
        }).start();
    }

    public static void install(Context context, Uri uri, String fileName, String category) throws InstallException {
        synchronized (INSTALL_LOCK) {
            installInternal(context, uri, fileName, category);
        }
    }

    private static void installInternal(Context context, Uri uri, String fileName, String category) throws InstallException {
        if (category == null || category.isEmpty()) throw new InstallException(context.getString(R.string.whp_err_no_category));
        // 目录名必须与 GeneralComponents 的小写标识一致,否则装进去也找不到
        category = category.toLowerCase(Locale.ENGLISH);

        if (isWineOrProton(category)) {
            if (!RootFS.find(context).isValid()) throw new InstallException(context.getString(R.string.whp_err_rootfs));
            File targetDir = getWineDir(context);
            if (!targetDir.isDirectory() && !targetDir.mkdirs()) throw new InstallException(context.getString(R.string.whp_err_mkdir));

            TarCompressorUtils.Type type = WhpInspector.detectCompression(context, uri);
            if (type == null) throw new InstallException(context.getString(R.string.whp_err_format));
            if (!TarCompressorUtils.extract(type, context, uri, targetDir, null)) {
                throw new InstallException(context.getString(R.string.whp_err_extract));
            }
            return;
        }

        // 非 wine 组件后续由 GeneralComponents 固定按 ZSTD 解压,源包必须是 zstd
        if (WhpInspector.detectCompression(context, uri) != TarCompressorUtils.Type.ZSTD) {
            throw new InstallException(context.getString(R.string.whp_err_component_zstd));
        }

        File targetFile = getTargetFile(context, category, fileName);
        if (targetFile == null) throw new InstallException(context.getString(R.string.whp_err_no_category));
        File targetDir = targetFile.getParentFile();
        if (targetDir != null && !targetDir.isDirectory() && !targetDir.mkdirs()) {
            throw new InstallException(context.getString(R.string.whp_err_mkdir));
        }
        // 上次安装中断留下的临时文件会被组件列表当成条目,先清掉
        if (targetDir != null) {
            File[] staleFiles = targetDir.listFiles((dir, name) -> name.endsWith(TEMP_EXTENSION));
            if (staleFiles != null) {
                for (File staleFile : staleFiles) staleFile.delete();
            }
        }

        InputStream sourceStream;
        try {
            sourceStream = WhpInspector.openStream(context, uri);
        }
        catch (IOException e) {
            throw new InstallException(context.getString(R.string.whp_err_io, String.valueOf(e.getMessage())));
        }
        if (sourceStream == null) throw new InstallException(context.getString(R.string.whp_err_read));

        // 先写临时文件再改名,覆盖安装失败时不会把原有组件弄坏
        File tempFile = new File(targetFile.getPath()+TEMP_EXTENSION);
        try (InputStream inStream = sourceStream;
             OutputStream outStream = new FileOutputStream(tempFile)) {
            byte[] buffer = new byte[StreamUtils.BUFFER_SIZE];
            int read;
            while ((read = inStream.read(buffer)) != -1) outStream.write(buffer, 0, read);
        }
        catch (IOException e) {
            tempFile.delete();
            throw new InstallException(context.getString(R.string.whp_err_io, String.valueOf(e.getMessage())));
        }

        if (!tempFile.renameTo(targetFile)) {
            tempFile.delete();
            throw new InstallException(context.getString(R.string.whp_err_io, targetFile.getName()));
        }
    }
}
