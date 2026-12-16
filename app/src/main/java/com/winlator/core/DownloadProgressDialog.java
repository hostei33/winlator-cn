package com.winlator.core;

import android.app.Activity;
import android.app.Dialog;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;

import com.google.android.material.progressindicator.CircularProgressIndicator;
import com.winlator.R;
import com.winlator.math.Mathf;

public class DownloadProgressDialog {
    private final Activity activity;
    private Dialog dialog;

    public DownloadProgressDialog(Activity activity) {
        this.activity = activity;
    }

    private void create() {
        if (dialog != null) return;
        dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        dialog.setCancelable(false);
        dialog.setCanceledOnTouchOutside(false);
        dialog.setContentView(R.layout.download_progress_dialog);

        Window window = dialog.getWindow();
        if (window != null) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
            window.clearFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        }
    }

    public void show() {
        show(null);
    }

    public void show(int textResId) {
        show(textResId, null);
    }

    public void show(Runnable onCancelCallback) {
        show(0, onCancelCallback);
    }

    /**
     * 不确定进度的场景(解压/安装/未知大小的拷贝):显示转圈并隐藏百分比,
     * 否则会一直停在 0% 让人以为卡住。
     */
    public void showIndeterminate(int textResId) {
        if (isShowing()) close();
        if (dialog == null) create();

        applyIndeterminate(true);
        if (textResId > 0) ((TextView)dialog.findViewById(R.id.TextView)).setText(textResId);
        try {
            dialog.show();
        }
        catch (Exception e) {}
    }

    private void applyIndeterminate(boolean indeterminate) {
        if (dialog == null) return;
        ((CircularProgressIndicator)dialog.findViewById(R.id.CircularProgressIndicator)).setIndeterminate(indeterminate);
        dialog.findViewById(R.id.TVProgress).setVisibility(indeterminate ? View.GONE : View.VISIBLE);
    }

    public void show(int textResId, final Runnable onCancelCallback) {
        if (isShowing()) return;
        close();
        if (dialog == null) create();

        // 上一次可能是转圈模式,回到确定进度模式(此时对话框未显示,切换是安全的)
        applyIndeterminate(false);
        if (textResId > 0) ((TextView)dialog.findViewById(R.id.TextView)).setText(textResId);

        setProgress(0);
        if (onCancelCallback != null) {
            dialog.findViewById(R.id.BTCancel).setOnClickListener((v) -> onCancelCallback.run());
            dialog.findViewById(R.id.LLBottomBar).setVisibility(View.VISIBLE);
        }
        // Activity 已销毁时 show 会抛 BadTokenException,进度框显示失败不应让流程崩溃
        try {
            dialog.show();
        }
        catch (Exception e) {}
    }

    public void setProgress(int progress) {
        if (dialog == null) return;
        progress = Mathf.clamp(progress, 0, 100);
        ((CircularProgressIndicator)dialog.findViewById(R.id.CircularProgressIndicator)).setProgress(progress);
        ((TextView)dialog.findViewById(R.id.TVProgress)).setText(progress+"%");
    }

    public void close() {
        try {
            if (dialog != null) {
                dialog.dismiss();
            }
        }
        catch (Exception e) {}
    }

    public void closeOnUiThread() {
        activity.runOnUiThread(this::close);
    }

    public boolean isShowing() {
        return dialog != null && dialog.isShowing();
    }
}
