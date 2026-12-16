package com.winlator;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.net.Uri;
import android.os.Bundle;
import android.view.MenuItem;

import androidx.annotation.IntRange;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.ActionBar;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.GravityCompat;
import androidx.drawerlayout.widget.DrawerLayout;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentManager;
import androidx.lifecycle.Lifecycle;
import androidx.preference.PreferenceManager;

import com.google.android.material.navigation.NavigationView;
import com.winlator.contentdialog.AboutDialog;
import com.winlator.contents.ContentsFragment;
import com.winlator.core.AppUtils;
import com.winlator.core.Callback;
import com.winlator.core.ComponentInstaller;
import com.winlator.core.LocaleHelper;
import com.winlator.core.PreloaderDialog;
import com.winlator.xenvironment.RootFS;
import com.winlator.xenvironment.RootFSInstaller;

import java.io.File;

public class MainActivity extends AppCompatActivity implements NavigationView.OnNavigationItemSelectedListener {
    public static final boolean DEBUG_MODE = false; // FIXME change to false
    public static final @IntRange(from = 1, to = 19) byte CONTAINER_PATTERN_COMPRESSION_LEVEL = 3;
    public static final byte PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE = 1;
    public static final byte OPEN_FILE_REQUEST_CODE = 2;
    public static final byte EDIT_INPUT_CONTROLS_REQUEST_CODE = 3;
    public static final byte OPEN_DIRECTORY_REQUEST_CODE = 4;
    public static final String EXTRA_WHP_PATH = "whp_path";
    public static final String EXTRA_WHP_CONFIRMED = "whp_confirmed";
    public static final String EXTRA_WHP_KIND = "whp_kind";
    public static final String EXTRA_WHP_CATEGORY = "whp_category";
    public static final String EXTRA_WHP_NAME = "whp_name";
    public static final String EXTRA_CONTENTS_CATEGORY = "contents_category";
    public static final String WHP_KIND_CONTAINER = "container";
    public static final String WHP_KIND_COMPONENT = "component";
    private static final String TAG = "WhpImport";
    private DrawerLayout drawerLayout;
    public final PreloaderDialog preloaderDialog = new PreloaderDialog(this);
    private boolean editInputControls = false;
    private int selectedProfileId;
    private Callback<Uri> openFileCallback;
    private SharedPreferences preferences;
    private Fragment currentFragment;
    // 外部打开 .whp 时先暂存,等 Activity 真正 resumed 再做 fragment 事务
    private String pendingWhpPath;
    private boolean pendingWhpConfirmed;
    private String pendingWhpKind;
    private String pendingWhpCategory;
    private String pendingWhpName;
    // 组件安装完成后要定位到的组件类别
    private String pendingContentsCategory;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        AppUtils.setActivityTheme(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.main_activity);

        drawerLayout = findViewById(R.id.DrawerLayout);
        NavigationView navigationView = findViewById(R.id.NavigationView);
        navigationView.setNavigationItemSelectedListener(this);

        setSupportActionBar(findViewById(R.id.Toolbar));
        ActionBar actionBar = getSupportActionBar();
        actionBar.setDisplayHomeAsUpEnabled(true);

        preferences = PreferenceManager.getDefaultSharedPreferences(this);

        Intent intent = getIntent();
        editInputControls = intent.getBooleanExtra("edit_input_controls", false);
        if (!editInputControls && savedInstanceState == null) {
            // 组件装好后跳过来:记录要定位的类别,由下面的 onNavigationItemSelected 消费
            pendingContentsCategory = intent.getStringExtra(EXTRA_CONTENTS_CATEGORY);
            if (pendingContentsCategory != null) intent.removeExtra(EXTRA_CONTENTS_CATEGORY);
        }
        if (editInputControls) {
            selectedProfileId = intent.getIntExtra("selected_profile_id", 0);
            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_back);
            onNavigationItemSelected(navigationView.getMenu().findItem(R.id.menu_item_input_controls));
            navigationView.setCheckedItem(R.id.menu_item_input_controls);
        }
        else {
            boolean showShortcutsFirst = preferences.getBoolean("show_shortcuts_first", false);
            int selectedMenuItemId = intent.getIntExtra("selected_menu_item_id", 0);
            int menuItemId = selectedMenuItemId > 0 ? selectedMenuItemId : (showShortcutsFirst ? R.id.menu_item_shortcuts : R.id.menu_item_containers);

            actionBar.setHomeAsUpIndicator(R.drawable.icon_action_bar_menu);
            onNavigationItemSelected(navigationView.getMenu().findItem(menuItemId));
            navigationView.setCheckedItem(menuItemId);
            if (!requestAppPermissions()) RootFSInstaller.installIfNeeded(this);

            int containerId = intent.getIntExtra("container_id", 0);
            String startPath = intent.getStringExtra("start_path");
            if (containerId > 0 && startPath != null) {
                showFragment(new ContainerFileManagerFragment(containerId, startPath));
            }
        }

        // 重建时从 Bundle 恢复未完成的导入(不能再读 intent,否则已完成的任务会重复执行)
        if (savedInstanceState != null) restorePendingWhp(savedInstanceState);
        else handleWhpImport(intent);
    }

    @Override
    protected void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        // 只在任务还没执行时保存:已消费的任务重建后不能再跑一遍
        if (pendingWhpPath != null) {
            outState.putString(EXTRA_WHP_PATH, pendingWhpPath);
            outState.putBoolean(EXTRA_WHP_CONFIRMED, pendingWhpConfirmed);
            outState.putString(EXTRA_WHP_KIND, pendingWhpKind);
            outState.putString(EXTRA_WHP_CATEGORY, pendingWhpCategory);
            outState.putString(EXTRA_WHP_NAME, pendingWhpName);
        }
    }

    private void restorePendingWhp(Bundle state) {
        String whpPath = state.getString(EXTRA_WHP_PATH);
        if (whpPath == null) return;
        pendingWhpPath = whpPath;
        pendingWhpConfirmed = state.getBoolean(EXTRA_WHP_CONFIRMED, false);
        pendingWhpKind = state.getString(EXTRA_WHP_KIND);
        pendingWhpCategory = state.getString(EXTRA_WHP_CATEGORY);
        pendingWhpName = state.getString(EXTRA_WHP_NAME);
    }

    // 外部打开 .whp:容器导出包交给容器页恢复,组件包(仅 wine/proton 需要环境)在这里安装
    private void handleWhpImport(Intent intent) {
        String whpPath = intent != null ? intent.getStringExtra(EXTRA_WHP_PATH) : null;
        if (whpPath == null) return;
        intent.removeExtra(EXTRA_WHP_PATH);

        pendingWhpPath = whpPath;
        pendingWhpConfirmed = intent.getBooleanExtra(EXTRA_WHP_CONFIRMED, false);
        pendingWhpKind = intent.getStringExtra(EXTRA_WHP_KIND);
        pendingWhpCategory = intent.getStringExtra(EXTRA_WHP_CATEGORY);
        pendingWhpName = intent.getStringExtra(EXTRA_WHP_NAME);
        // onNewIntent 时 Activity 可能已处于 stopped(onSaveInstanceState 之后不能再提交事务),交给 onResume
        if (getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)) applyPendingWhpImport();
    }

    /**
     * 新安装后首次运行会先解压 rootfs,此时挂起的导入不能丢:
     * 环境没就绪就保留待办,等 RootFSInstaller 装完回调 onRootFSInstalled 再继续。
     */
    private void applyPendingWhpImport() {
        if (pendingWhpPath == null) return;
        // 环境正在安装/重装时会清空 rootfs,此时不能开始恢复,等 onRootFSInstalled 回调
        if (RootFSInstaller.isInstalling()) return;
        if (!RootFS.find(this).isValid()) {
            // 环境没就绪:确保安装在进行。Activity 重建后旧实例的完成回调会丢,这里兜底重试。
            // 权限未授予时交给 onRequestPermissionsResult 触发,避免安装对话框和权限弹窗叠在一起
            if (!RootFSInstaller.isInstalling()
                    && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) {
                RootFSInstaller.installIfNeeded(this);
            }
            return;
        }

        String whpPath = pendingWhpPath;
        boolean confirmed = pendingWhpConfirmed;
        String kind = pendingWhpKind;
        String category = pendingWhpCategory;
        String name = pendingWhpName;
        pendingWhpPath = null;
        pendingWhpKind = null;
        pendingWhpCategory = null;
        pendingWhpName = null;

        if (WHP_KIND_COMPONENT.equals(kind)) {
            installPendingComponent(new File(whpPath), category, name);
            return;
        }

        if (!(currentFragment instanceof ContainersFragment)) {
            showFragment(new ContainersFragment());
            // 侧边栏高亮要跟着切到容器页,否则还停在用户上次的菜单项
            NavigationView navigationView = findViewById(R.id.NavigationView);
            if (navigationView != null) navigationView.setCheckedItem(R.id.menu_item_containers);
        }
        getSupportFragmentManager().executePendingTransactions();

        if (currentFragment instanceof ContainersFragment) {
            ((ContainersFragment)currentFragment).restoreFromExternal(new File(whpPath), confirmed);
        }
    }

    // rootfs 安装完成回调:安装期间用户可能切到后台,此时不能提交 fragment 事务,留给 onResume
    public void onRootFSInstalled() {
        if (isFinishing() || isDestroyed()) return;
        if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)) return;
        applyPendingWhpImport();
    }

    private void installPendingComponent(File file, String category, String name) {
        if (file == null || !file.isFile()) {
            AppUtils.showToast(this, getString(R.string.whp_import_failed, getString(R.string.whp_err_read)));
            return;
        }

        ComponentInstaller.installWithProgress(this, Uri.fromFile(file), name, category, () -> {
            deleteCacheCopy(file);
            openContentsPage(category);
        }, () -> deleteCacheCopy(file));
    }

    // 外部导入复制到缓存目录的临时包,用完即删
    private void deleteCacheCopy(File file) {
        if (file.getPath().startsWith(getCacheDir().getPath()+File.separator)) file.delete();
    }

    // 组件装好后切到组件管理页并定位到对应类别
    private void openContentsPage(String category) {
        if (category == null) return;
        pendingContentsCategory = category;
        // onNewIntent 可能发生在 Activity 尚未恢复时(后台被唤起),此时不能做 fragment 事务,留给 onResume
        if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) return;
        applyPendingContentsCategory();
    }

    private void applyPendingContentsCategory() {
        String category = pendingContentsCategory;
        if (category == null) return;
        if (!getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)) return;

        NavigationView navigationView = findViewById(R.id.NavigationView);
        if (navigationView == null) {
            showFragment(ContentsFragment.newInstance(category));
            pendingContentsCategory = null;
            return;
        }
        MenuItem item = navigationView.getMenu().findItem(R.id.menu_item_contents);
        if (item != null) onNavigationItemSelected(item);
        navigationView.setCheckedItem(R.id.menu_item_contents);
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyPendingWhpImport();
        applyPendingContentsCategory();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWhpImport(intent);

        String contentsCategory = intent != null ? intent.getStringExtra(EXTRA_CONTENTS_CATEGORY) : null;
        if (contentsCategory != null) {
            intent.removeExtra(EXTRA_CONTENTS_CATEGORY);
            openContentsPage(contentsCategory);
        }
    }

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(LocaleHelper.setSystemLocale(newBase));
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                RootFSInstaller.installIfNeeded(this);
            }
            else finish();
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == MainActivity.OPEN_FILE_REQUEST_CODE && resultCode == Activity.RESULT_OK) {
            if (openFileCallback != null) {
                openFileCallback.call(data.getData());
                openFileCallback = null;
            }
        }
    }

    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if ((newConfig.orientation == Configuration.ORIENTATION_LANDSCAPE ||
            newConfig.orientation == Configuration.ORIENTATION_PORTRAIT) && currentFragment instanceof BaseFileManagerFragment) {
            ((BaseFileManagerFragment)currentFragment).onOrientationChanged();
        }
    }

    @Override
    public void onBackPressed() {
        if (editInputControls) {
            setResult(RESULT_OK);
            finish();
            return;
        }

        if (currentFragment != null && currentFragment.isVisible()) {
            if (currentFragment instanceof BaseFileManagerFragment) {
                BaseFileManagerFragment fileManagerFragment = (BaseFileManagerFragment)currentFragment;
                if (fileManagerFragment.onBackPressed()) return;
            }
            else if (currentFragment instanceof ContainersFragment) {
                finish();
            }
        }

        showFragment(new ContainersFragment());
    }

    public void setOpenFileCallback(Callback<Uri> openFileCallback) {
        this.openFileCallback = openFileCallback;
    }

    private boolean requestAppPermissions() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) return false;

        String[] permissions = new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE, Manifest.permission.READ_EXTERNAL_STORAGE};
        ActivityCompat.requestPermissions(this, permissions, PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem menuItem) {
        int itemId = menuItem.getItemId();
        if (itemId == R.id.menu_item_add ||
            itemId == R.id.icon_action_bar_re ||
            itemId == R.id.menu_item_home ||
            itemId == R.id.menu_item_view_style ||
            itemId == R.id.menu_item_new_folder) {
            return super.onOptionsItemSelected(menuItem);
        }
        else {
            if (editInputControls) {
                setResult(RESULT_OK);
                finish();
            }
            else {
                if (currentFragment instanceof BaseFileManagerFragment) {
                    BaseFileManagerFragment fileManagerFragment = (BaseFileManagerFragment)currentFragment;
                    if (fileManagerFragment.onOptionsMenuClicked()) return true;
                }
                drawerLayout.openDrawer(GravityCompat.START);
            }
            return true;
        }
    }

    @Override
    public boolean onNavigationItemSelected(@NonNull MenuItem item) {
        FragmentManager fragmentManager = getSupportFragmentManager();
        if (fragmentManager.getBackStackEntryCount() > 0) {
            fragmentManager.popBackStack(null, FragmentManager.POP_BACK_STACK_INCLUSIVE);
        }

        switch (item.getItemId()) {
            case R.id.menu_item_shortcuts:
                preferences.edit().putBoolean("show_shortcuts_first", true).apply();
                showFragment(new ShortcutsFragment());
                break;
            case R.id.menu_item_containers:
                preferences.edit().putBoolean("show_shortcuts_first", false).apply();
                showFragment(new ContainersFragment());
                break;
            case R.id.menu_item_input_controls:
                showFragment(InputControlsFragment.newInstance(selectedProfileId));
                break;
            case R.id.menu_item_contents:
                showFragment(pendingContentsCategory != null ? ContentsFragment.newInstance(pendingContentsCategory) : new ContentsFragment());
                pendingContentsCategory = null;
                break;
            case R.id.menu_item_settings:
                showFragment(new SettingsFragment());
                break;
            case R.id.menu_item_about:
                (new AboutDialog(this)).show();
                break;
        }
        return true;
    }

    public void showFragment(Fragment fragment) {
        FragmentManager fragmentManager = getSupportFragmentManager();
        fragmentManager.beginTransaction()
            .replace(R.id.FLFragmentContainer, fragment)
            .commit();

        drawerLayout.closeDrawer(GravityCompat.START);
        currentFragment = fragment;
    }
}