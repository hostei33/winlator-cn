package com.winlator;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.format.Formatter;
import android.util.Log;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.winlator.core.AppUtils;
import com.winlator.core.ComponentInstaller;
import com.winlator.core.DownloadProgressDialog;
import com.winlator.core.StreamUtils;
import com.winlator.core.TarCompressorUtils;
import com.winlator.core.WhpInspector;
import com.winlator.xenvironment.RootFS;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 外部(系统/第三方文件管理器)打开 .whp 的入口。
 * 先按内容判别是容器导出包还是组件包,再分流:
 * - 容器导出包:落地成本地路径后交给 MainActivity 走既有恢复流程
 * - 组件包:在本 Activity 内安装,避免跨 Activity 传递临时授权的 URI;
 *   wine/proton 需要 rootfs,新装首次运行数据包还没解压时也交给 MainActivity 等环境就绪
 */
public class WhpImportActivity extends AppCompatActivity {
    private static final String TAG = "WhpImport";
    private static final String CACHE_DIR = "whp-import";

    private final AtomicBoolean busy = new AtomicBoolean(false);
    private DownloadProgressDialog progressDialog;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppUtils.setActivityTheme(this);
        super.onCreate(savedInstanceState);
        progressDialog = new DownloadProgressDialog(this);

        Uri uri = getIntent() != null ? getIntent().getData() : null;
        if (uri == null) {
            fail(getString(R.string.whp_import_unknown_file));
            return;
        }
        analyze(uri);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // singleTop 下再次收到打开请求:重建以复用同一套识别/确认流程
        if (busy.get()) {
            AppUtils.showToast(this, R.string.whp_import_busy);
            return;
        }
        if (isFinishing() || isDestroyed()) return;
        recreate();
    }

    @Override
    public void onBackPressed() {
        if (busy.get()) return;
        super.onBackPressed();
    }

    private void analyze(Uri uri) {
        progressDialog.show(R.string.whp_import_analyzing);
        new Thread(() -> {
            String fileName = WhpInspector.displayName(this, uri);
            long size = WhpInspector.size(this, uri);
            WhpInspector.Kind kind = WhpInspector.detect(this, uri);
            String category = kind == WhpInspector.Kind.COMPONENT ? ComponentInstaller.detectCategory(fileName) : null;
            String metaText = kind == WhpInspector.Kind.CONTAINER ? buildMetaText(uri) : null;

            // 我们同时注册了 octet-stream,别的未知文件也可能被导到这里,名字不是 .whp 就拒绝
            boolean wrongName = fileName != null && fileName.contains(".") && !WhpInspector.isWhpName(fileName);
            runOnUiThread(() -> {
                progressDialog.close();
                if (isFinishing() || isDestroyed()) return;
                if (kind == WhpInspector.Kind.UNKNOWN || wrongName) {
                    fail(getString(R.string.whp_import_unknown_file));
                    return;
                }
                showConfirm(uri, kind, fileName, size, category, metaText);
            });
        }).start();
    }

    private void showConfirm(Uri uri, WhpInspector.Kind kind, String fileName, long size, String category, String metaText) {
        String displayName = fileName != null ? fileName : getString(R.string.whp_import_default_name);
        StringBuilder message = new StringBuilder();
        message.append(getString(R.string.whp_import_line_type,
                getString(kind == WhpInspector.Kind.CONTAINER ? R.string.whp_import_kind_container : R.string.whp_import_kind_component))).append('\n');
        message.append(getString(R.string.whp_import_line_file, displayName)).append('\n');
        if (size > 0) message.append(getString(R.string.whp_import_line_size, Formatter.formatShortFileSize(this, size))).append('\n');
        if (category != null) message.append(getString(R.string.whp_import_line_category, category)).append('\n');
        if (metaText != null && !metaText.isEmpty()) message.append(metaText);
        String caller = getCallerPackage();
        if (caller != null) message.append(getString(R.string.whp_import_line_source, caller)).append('\n');

        new AlertDialog.Builder(this)
                .setTitle(R.string.whp_import_title)
                .setMessage(message.toString().trim())
                .setPositiveButton(R.string.whp_import_confirm, (dialog, which) -> onConfirmed(uri, kind, fileName, category))
                .setNegativeButton(R.string.whp_import_cancel, (dialog, which) -> finish())
                .setCancelable(false)
                .show();
    }

    private void onConfirmed(Uri uri, WhpInspector.Kind kind, String fileName, String category) {
        if (kind == WhpInspector.Kind.CONTAINER) {
            handOffToMainApp(uri, fileName, MainActivity.WHP_KIND_CONTAINER, null);
        }
        else if (category == null) {
            chooseCategory(uri, fileName);
        }
        else {
            installComponent(uri, fileName, category);
        }
    }

    private void chooseCategory(Uri uri, String fileName) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.whp_import_choose_category)
                .setItems(ComponentInstaller.CATEGORIES, (dialog, which) ->
                        installComponent(uri, fileName, ComponentInstaller.CATEGORIES[which]))
                .setNegativeButton(R.string.whp_import_cancel, (dialog, which) -> finish())
                .setCancelable(false)
                .show();
    }

    private void installComponent(Uri uri, String fileName, String category) {
        // wine/proton 要解压进 rootfs:新安装首次运行还没解压数据包时,交给主界面等环境就绪再装
        if (ComponentInstaller.isWineOrProton(category) && !RootFS.find(this).isValid()) {
            handOffToMainApp(uri, fileName, MainActivity.WHP_KIND_COMPONENT, category);
            return;
        }

        File targetFile = ComponentInstaller.getTargetFile(this, category, fileName);
        if (targetFile != null && targetFile.isFile()) {
            new AlertDialog.Builder(this)
                    .setMessage(getString(R.string.whp_import_overwrite, targetFile.getName()))
                    .setPositiveButton(R.string.whp_import_confirm, (dialog, which) -> doInstallComponent(uri, fileName, category))
                    .setNegativeButton(R.string.whp_import_cancel, (dialog, which) -> finish())
                    .setCancelable(false)
                    .show();
            return;
        }
        doInstallComponent(uri, fileName, category);
    }

    private void doInstallComponent(Uri uri, String fileName, String category) {
        if (!busy.compareAndSet(false, true)) return;
        ComponentInstaller.installWithProgress(this, uri, fileName, category, () -> {
            // 装好后跳回主界面并定位到刚装好的组件类别
            Intent intent = new Intent(this, MainActivity.class);
            intent.putExtra("selected_menu_item_id", R.id.menu_item_contents);
            intent.putExtra(MainActivity.EXTRA_CONTENTS_CATEGORY, category);
            intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(intent);
            finish();
        }, () -> {
            // 失败时复位 busy,否则返回键一直被拦、Activity 无法退出
            busy.set(false);
            finish();
        });
    }

    /**
     * 落地成本地路径后交给主界面处理:容器包走恢复,组件包在环境就绪后安装。
     * 落地是必须的 —— ACTION_VIEW 的读权限绑定本 Activity,不能跨 Activity 传 URI。
     */
    private void handOffToMainApp(Uri uri, String fileName, String kind, String category) {
        if (!busy.compareAndSet(false, true)) return;
        // provider 报不出大小时进度无从计算,用转圈
        final long totalSize = WhpInspector.size(this, uri);
        if (totalSize > 0) progressDialog.show(R.string.whp_import_preparing);
        else progressDialog.showIndeterminate(R.string.whp_import_preparing);
        new Thread(() -> {
            try {
                // 能从 URI 还原出真实路径时零拷贝,否则复制到缓存目录
                File localFile = WhpInspector.resolveLocalFile(this, uri);
                if (localFile == null) localFile = copyToCache(uri, fileName, totalSize);
                if (localFile == null || !localFile.isFile()) throw new IOException(getString(R.string.whp_err_read));

                final File finalFile = localFile;
                runOnUiThread(() -> {
                    progressDialog.close();
                    if (isFinishing() || isDestroyed()) return;
                    Intent intent = new Intent(this, MainActivity.class);
                    intent.putExtra(MainActivity.EXTRA_WHP_PATH, finalFile.getAbsolutePath());
                    intent.putExtra(MainActivity.EXTRA_WHP_KIND, kind);
                    if (MainActivity.WHP_KIND_CONTAINER.equals(kind)) {
                        intent.putExtra(MainActivity.EXTRA_WHP_CONFIRMED, true);
                    }
                    else {
                        intent.putExtra(MainActivity.EXTRA_WHP_CATEGORY, category);
                        intent.putExtra(MainActivity.EXTRA_WHP_NAME, fileName);
                    }
                    intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    startActivity(intent);
                    finish();
                });
            }
            catch (Exception e) {
                Log.e(TAG, "hand off failed", e);
                runOnUiThread(() -> {
                    progressDialog.close();
                    if (isFinishing() || isDestroyed()) return;
                    fail(getString(R.string.whp_import_failed, String.valueOf(e.getMessage())));
                });
            }
        }).start();
    }

    private File copyToCache(Uri uri, String fileName, long totalSize) throws IOException {
        File cacheDir = new File(getCacheDir(), CACHE_DIR);
        if (!cacheDir.isDirectory() && !cacheDir.mkdirs()) throw new IOException(getString(R.string.whp_err_mkdir));

        File destFile = new File(cacheDir, sanitizeFileName(fileName));
        if (!destFile.getParentFile().equals(cacheDir)) throw new IOException(getString(R.string.whp_err_read));
        long doneSize = 0;
        int lastPercent = -1;

        try (InputStream inStream = WhpInspector.openStream(this, uri);
             OutputStream outStream = new FileOutputStream(destFile)) {
            if (inStream == null) throw new IOException(getString(R.string.whp_err_read));
            byte[] buffer = new byte[StreamUtils.BUFFER_SIZE];
            int read;
            while ((read = inStream.read(buffer)) != -1) {
                outStream.write(buffer, 0, read);
                doneSize += read;
                if (totalSize > 0) {
                    int percent = (int)(doneSize * 100 / totalSize);
                    if (percent != lastPercent) {
                        lastPercent = percent;
                        final int progress = percent;
                        runOnUiThread(() -> progressDialog.setProgress(progress));
                    }
                }
            }
        }
        catch (IOException e) {
            // 失败时不留半截缓存(可能是 GB 级)
            destFile.delete();
            throw e;
        }
        return destFile;
    }

    private String buildMetaText(Uri uri) {
        byte[] meta = TarCompressorUtils.readMeta(this, uri);
        if (meta == null) return null;
        try {
            JSONObject metaObject = new JSONObject(new String(meta, "UTF-8"));
            StringBuilder builder = new StringBuilder();
            String name = metaObject.optString("name", "");
            if (!name.isEmpty()) builder.append(getString(R.string.meta_name, name)).append('\n');
            String author = metaObject.optString("author", "");
            if (!author.isEmpty()) builder.append(getString(R.string.meta_author, author)).append('\n');
            String emulatorVersion = metaObject.optString("emulatorVersion", "");
            if (!emulatorVersion.isEmpty()) builder.append(getString(R.string.meta_emulator_version, emulatorVersion)).append('\n');
            String mobileNote = metaObject.optString("mobileNote", "");
            if (!mobileNote.isEmpty()) builder.append(getString(R.string.meta_mobile_note, mobileNote)).append('\n');
            if (metaObject.optBoolean("lite", false)) builder.append(getString(R.string.meta_lite)).append('\n');
            return builder.toString();
        }
        catch (Exception e) {
            Log.d(TAG, "meta parse failed: "+e);
            return null;
        }
    }

    private String sanitizeFileName(String fileName) {
        if (fileName == null || fileName.trim().isEmpty()) return getString(R.string.whp_import_default_name);
        String name = fileName.trim().replace('/', '_').replace('\\', '_');
        while (name.contains("..")) name = name.replace("..", "_");
        return name.isEmpty() ? getString(R.string.whp_import_default_name) : name;
    }

    private String getCallerPackage() {
        Uri referrer = getReferrer();
        return referrer != null ? referrer.getAuthority() : null;
    }

    private void fail(String message) {
        AppUtils.showToast(this, message);
        finish();
    }
}
