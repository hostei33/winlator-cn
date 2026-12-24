package com.winlator.contentdialog;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.Spinner;
import android.widget.TextView;

import com.winlator.R;
import com.winlator.core.AppUtils;
import com.winlator.core.GPUHelper;
import com.winlator.core.GeneralComponents;
import com.winlator.core.KeyValueSet;
import com.winlator.core.PanvkDriver;
import com.winlator.core.StringUtils;
import com.winlator.widget.MultiSelectionComboBox;
import com.winlator.xenvironment.components.VortekRendererComponent;

import java.util.ArrayList;
import java.util.List;

public class VortekConfigDialog extends ContentDialog {
    public static final GPUHelper.VkPresentMode DEFAULT_PRESENT_MODE = GPUHelper.VkPresentMode.MAILBOX;
    public static final String DEFAULT_VK_MAX_VERSION = GPUHelper.vkVersionMajor(VortekRendererComponent.VK_MAX_VERSION)+"."+GPUHelper.vkVersionMinor(VortekRendererComponent.VK_MAX_VERSION);

    /**
     * Vortek driver modes. PanVK lives inside the Vortek renderer (which owns
     * the guest ICD) with a PanVK driver loaded host-side, so both share one
     * dialog and one guest Vulkan slot.
     */
    public static final String DRIVER_SYSTEM = "system";
    public static final String DRIVER_ADRENOTOOLS = "adrenotools";
    public static final String DRIVER_PANVK = "panvk";

    public VortekConfigDialog(final View anchor) {
        super(anchor.getContext(), R.layout.vortek_config_dialog);
        Context context = anchor.getContext();
        setIcon(R.drawable.icon_display_settings);
        setTitle("Vortek "+context.getString(R.string.configuration));

        final Spinner sVortekDriver = findViewById(R.id.SVortekDriver);
        final View llAdrenotoolsSection = findViewById(R.id.LLAdrenotoolsSection);
        final View llPanvkSection = findViewById(R.id.LLPanvkSection);
        final Spinner sAdrenotoolsDriver = findViewById(R.id.SAdrenotoolsDriver);
        final Spinner sPanvkDriver = findViewById(R.id.SPanvkDriver);
        final TextView tvPanvkDriverStatus = findViewById(R.id.TVPanvkDriverStatus);
        final Spinner sVkMaxVersion = findViewById(R.id.SVkMaxVersion);
        final Spinner sMaxDeviceMemory = findViewById(R.id.SMaxDeviceMemory);
        final Spinner sImageCacheSize = findViewById(R.id.SImageCacheSize);
        final Spinner sResourceMemoryType = findViewById(R.id.SResourceMemoryType);
        final MultiSelectionComboBox mscbExposedExtensions = findViewById(R.id.MSCBExposedExtensions);
        final Spinner sPresentMode = findViewById(R.id.SPresentMode);
        final Spinner sFramerate = findViewById(R.id.SFramerate);
        final CheckBox cbAsyncPipelineCreation = findViewById(R.id.CBAsyncPipelineCreation);
        final Spinner sPanvkHeapMb = findViewById(R.id.SPanvkHeapMb);
        final Spinner sPanvkTilerHeapMb = findViewById(R.id.SPanvkTilerHeapMb);
        final Spinner sPanvkPolyHeapMb = findViewById(R.id.SPanvkPolyHeapMb);
        final CheckBox cbPanvkStencilLate = findViewById(R.id.CBStencilLate);
        final CheckBox cbPanvkTrace = findViewById(R.id.CBTrace);
        final CheckBox cbPanvkAtomStride = findViewById(R.id.CBPanvkAtomStride);
        final CheckBox cbPanvkFristOneWrapper = findViewById(R.id.CBPanvkFristOneWrapper);
        final View tvPanvkWrapperHint = findViewById(R.id.TVPanvkFristOneWrapperHint);

        final String[] deviceExtensions = GPUHelper.vkGetDeviceExtensions();
        mscbExposedExtensions.setPopupWindowWidth(360);
        mscbExposedExtensions.setDisplayText(context.getString(R.string.multiselection_combobox_display_text));
        mscbExposedExtensions.setItems(deviceExtensions);

        KeyValueSet config = new KeyValueSet(anchor.getTag());
        final String initialMode = resolveDriverMode(context, config);

        // The bundled packages are seeded before any spinner reads the driver
        // directory, so a fresh install already offers the matching PanVK
        // driver. Only the vendor's own modes are listed.
        final boolean maliGpu = GPUHelper.isMaliGpu(context);
        final boolean adrenoGpu = GPUHelper.isAdrenoGpu(context);
        if (maliGpu || initialMode.equals(DRIVER_PANVK)) {
            PanvkDriver.ensureBundledDriver(context);
        }

        final ArrayList<String> modeIds = new ArrayList<>();
        modeIds.add(DRIVER_SYSTEM);
        if (adrenoGpu || initialMode.equals(DRIVER_ADRENOTOOLS)) modeIds.add(DRIVER_ADRENOTOOLS);
        if (maliGpu || initialMode.equals(DRIVER_PANVK)) modeIds.add(DRIVER_PANVK);

        final String[] modeItems = new String[modeIds.size()];
        for (int i = 0; i < modeIds.size(); i++) {
            String mode = modeIds.get(i);
            modeItems[i] = DRIVER_ADRENOTOOLS.equals(mode) ? context.getString(R.string.adrenotools_driver)
                         : DRIVER_PANVK.equals(mode) ? "PanVK"
                         : context.getString(R.string.system);
        }
        sVortekDriver.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, modeItems));
        int initialModePosition = modeIds.indexOf(initialMode);
        sVortekDriver.setSelection(Math.max(initialModePosition, 0), false);

        GeneralComponents.initViews(GeneralComponents.Type.ADRENOTOOLS_DRIVER,
            findViewById(R.id.AdrenotoolsDriverToolbox), sAdrenotoolsDriver,
            config.get("adrenotoolsDriver"), "", item -> !item.equalsIgnoreCase("System") && !PanvkDriver.isPanvkDriver(context, item));

        String defaultPanvkDriver = PanvkDriver.getDefaultDriver(context);
        GeneralComponents.initViews(GeneralComponents.Type.ADRENOTOOLS_DRIVER,
            findViewById(R.id.PanvkDriverToolbox), sPanvkDriver,
            getPanvkDriverName(context, config), defaultPanvkDriver != null ? defaultPanvkDriver : "",
            item -> PanvkDriver.isPanvkDriver(context, item));

        if (!PanvkDriver.hasWrapper(context)) {
            cbPanvkFristOneWrapper.setVisibility(View.GONE);
            tvPanvkWrapperHint.setVisibility(View.GONE);
        }

        String exposedDeviceExtensionsVal = config.get("exposedDeviceExtensions", "all");
        if (exposedDeviceExtensionsVal.contains("|")) exposedDeviceExtensionsVal = "all";

        if (exposedDeviceExtensionsVal.equals("all")) {
            mscbExposedExtensions.setSelectedItems(deviceExtensions);
        }
        else if (!exposedDeviceExtensionsVal.isEmpty()) {
            String[] selectedItems = exposedDeviceExtensionsVal.split(":");
            mscbExposedExtensions.setSelectedItems(selectedItems.length > 0 ? selectedItems : deviceExtensions);
        }

        final Runnable updateSections = () -> {
            String mode = currentMode(sVortekDriver, modeIds);
            llAdrenotoolsSection.setVisibility(mode.equals(DRIVER_ADRENOTOOLS) ? View.VISIBLE : View.GONE);
            llPanvkSection.setVisibility(mode.equals(DRIVER_PANVK) ? View.VISIBLE : View.GONE);
            updatePanvkDriverStatus(context, sPanvkDriver, tvPanvkDriverStatus);
        };

        sVortekDriver.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateSections.run();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        sPanvkDriver.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updatePanvkDriverStatus(context, sPanvkDriver, tvPanvkDriverStatus);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                tvPanvkDriverStatus.setVisibility(View.GONE);
            }
        });

        updateSections.run();

        AppUtils.setSpinnerSelectionFromValue(sVkMaxVersion, config.get("vkMaxVersion", DEFAULT_VK_MAX_VERSION));
        AppUtils.setSpinnerSelectionFromMemorySize(sMaxDeviceMemory, config.get("maxDeviceMemory", "0"));
        AppUtils.setSpinnerSelectionFromNumber(sImageCacheSize, config.get("imageCacheSize", String.valueOf(VortekRendererComponent.IMAGE_CACHE_SIZE)));
        sResourceMemoryType.setSelection(config.getInt("resourceMemoryType"));
        sPresentMode.setSelection(config.getInt("presentMode", DEFAULT_PRESENT_MODE.ordinal()), false);
        AppUtils.setSpinnerSelectionFromIdentifier(sFramerate, config.get("framerate", "0"));
        cbAsyncPipelineCreation.setChecked(config.getBoolean("asyncPipelineCreation"));

        // PanVK heap/behavior knobs (host-process environment, applied by
        // PanvkRendererComponent before the driver is opened).
        selectMemorySize(sPanvkHeapMb, config.get("heapMb"));
        selectMemorySize(sPanvkTilerHeapMb, config.get("tilerHeapMb"));
        selectMemorySize(sPanvkPolyHeapMb, config.get("polyHeapMb"));
        cbPanvkStencilLate.setChecked(config.getBoolean("stencilLate"));
        cbPanvkTrace.setChecked(config.getBoolean("trace"));
        cbPanvkAtomStride.setChecked(config.getBoolean("atomStride"));
        cbPanvkFristOneWrapper.setChecked(config.getBoolean("fristoneWrapper"));

        setOnConfirmCallback(() -> {
            String mode = currentMode(sVortekDriver, modeIds);
            KeyValueSet newConfig = new KeyValueSet();
            newConfig.put("vortekDriver", mode);
            // Only the active mode's driver is stored; otherwise a hidden
            // spinner's arbitrary selection (or a stale key from a previous
            // mode) would be treated as a component reference.
            newConfig.put("adrenotoolsDriver", DRIVER_ADRENOTOOLS.equals(mode) ? selectedItem(sAdrenotoolsDriver, "") : "");
            newConfig.put("panvkDriver", DRIVER_PANVK.equals(mode) ? selectedItem(sPanvkDriver, "") : "");
            newConfig.put("vkMaxVersion", StringUtils.parseNumber(sVkMaxVersion.getSelectedItem(), "0"));
            newConfig.put("maxDeviceMemory", StringUtils.parseMemorySize(sMaxDeviceMemory.getSelectedItem()));
            newConfig.put("imageCacheSize", StringUtils.parseNumber(sImageCacheSize.getSelectedItem()));
            newConfig.put("resourceMemoryType", sResourceMemoryType.getSelectedItemPosition());
            newConfig.put("presentMode", sPresentMode.getSelectedItemPosition());
            newConfig.put("framerate", StringUtils.parseNumber(sFramerate.getSelectedItem()));
            newConfig.put("asyncPipelineCreation", cbAsyncPipelineCreation.isChecked());
            newConfig.put("heapMb", StringUtils.parseNumber(sPanvkHeapMb.getSelectedItem(), ""));
            newConfig.put("tilerHeapMb", StringUtils.parseNumber(sPanvkTilerHeapMb.getSelectedItem(), ""));
            newConfig.put("polyHeapMb", StringUtils.parseNumber(sPanvkPolyHeapMb.getSelectedItem(), ""));
            newConfig.put("stencilLate", cbPanvkStencilLate.isChecked() ? "1" : "0");
            newConfig.put("trace", cbPanvkTrace.isChecked() ? "1" : "0");
            newConfig.put("atomStride", cbPanvkAtomStride.isChecked() ? "1" : "0");
            newConfig.put("fristoneWrapper", cbPanvkFristOneWrapper.isChecked() ? "1" : "0");

            String[] selectedItems = mscbExposedExtensions.getSelectedItems();
            if (selectedItems.length > 0) {
                if (selectedItems.length == deviceExtensions.length) {
                    newConfig.put("exposedDeviceExtensions", "all");
                }
                else newConfig.put("exposedDeviceExtensions", String.join(":", selectedItems));
            }
            anchor.setTag(newConfig.toString());
        });
    }

    private static String selectedItem(Spinner spinner, String fallback) {
        Object selected = spinner.getSelectedItem();
        return selected != null ? selected.toString() : fallback;
    }

    private static String currentMode(Spinner sVortekDriver, List<String> modeIds) {
        int position = sVortekDriver.getSelectedItemPosition();
        return position >= 0 && position < modeIds.size() ? modeIds.get(position) : DRIVER_SYSTEM;
    }

    /**
     * Which driver mode a stored config selects. Configs written before the
     * PanVK merge have no {@code vortekDriver} key: they used
     * {@code adrenotoolsDriver} directly, and a PanVK package there means the
     * container ran on the old PanVK slot.
     */
    public static String resolveDriverMode(Context context, KeyValueSet config) {
        if (config == null) return DRIVER_SYSTEM;
        String mode = config.get("vortekDriver", "");
        if (mode.equals(DRIVER_ADRENOTOOLS) || mode.equals(DRIVER_PANVK) || mode.equals(DRIVER_SYSTEM)) return mode;

        String driver = config.get("adrenotoolsDriver", "");
        if (!driver.isEmpty() && !driver.equalsIgnoreCase("System")) {
            return PanvkDriver.isPanvkDriver(context, driver) ? DRIVER_PANVK : DRIVER_ADRENOTOOLS;
        }
        return DRIVER_SYSTEM;
    }

    /** Selected PanVK package, including legacy configs that stored it under adrenotoolsDriver. */
    public static String getPanvkDriverName(Context context, KeyValueSet config) {
        if (config == null) return "";
        String driver = config.get("panvkDriver", "");
        if (!driver.isEmpty()) return driver;
        String legacy = config.get("adrenotoolsDriver", "");
        return PanvkDriver.isPanvkDriver(context, legacy) ? legacy : "";
    }

    private static void selectMemorySize(Spinner spinner, String value) {
        if (value == null || value.isEmpty() || !AppUtils.setSpinnerSelectionFromNumber(spinner, value)) {
            spinner.setSelection(0, false);
        }
    }

    private static void updatePanvkDriverStatus(Context context, Spinner spinner, TextView status) {
        Object selected = spinner.getSelectedItem();
        String driver = selected != null ? selected.toString() : "";
        if (driver.isEmpty()) {
            status.setVisibility(View.GONE);
            return;
        }

        if (PanvkDriver.getLibraryPath(context, driver) == null) {
            status.setText(context.getString(R.string.panvk_driver_library_missing, driver));
            status.setVisibility(View.VISIBLE);
            return;
        }

        List<String> missing = PanvkDriver.getMissingLibraries(context, driver);
        if (!missing.isEmpty()) {
            status.setText(context.getString(R.string.panvk_driver_status_unloadable, TextUtils.join(", ", missing)));
            status.setVisibility(View.VISIBLE);
            return;
        }

        status.setVisibility(View.GONE);
    }

    /**
     * Context-aware restart check. Resolves legacy configs that predate the
     * {@code vortekDriver} key through resolveDriverMode(), so an unchanged
     * legacy driver does not trigger a restart and a changed one is not missed.
     */
    public static boolean isRequireRestart(Context context, String oldGraphicsDriverConfig, String newGraphicsDriverConfig) {
        if (oldGraphicsDriverConfig == null) oldGraphicsDriverConfig = "";
        if (newGraphicsDriverConfig == null) newGraphicsDriverConfig = "";
        if (oldGraphicsDriverConfig.equals(newGraphicsDriverConfig)) return false;

        KeyValueSet oldConfig = new KeyValueSet(oldGraphicsDriverConfig);
        KeyValueSet newConfig = new KeyValueSet(newGraphicsDriverConfig);
        String oldMode = resolveDriverMode(context, oldConfig);
        String newMode = resolveDriverMode(context, newConfig);
        if (!oldMode.equals(newMode)) return true;
        if (oldMode.equals(DRIVER_PANVK)) {
            if (!getPanvkDriverName(context, oldConfig).equals(getPanvkDriverName(context, newConfig))) return true;
            return oldConfig.getBoolean("fristoneWrapper") != newConfig.getBoolean("fristoneWrapper");
        }
        if (oldMode.equals(DRIVER_ADRENOTOOLS)) {
            return !oldConfig.get("adrenotoolsDriver", "").equals(newConfig.get("adrenotoolsDriver", ""));
        }
        return false;
    }

    public static boolean isRequireRestart(String oldGraphicsDriverConfig, String newGraphicsDriverConfig) {
        if (oldGraphicsDriverConfig == null) oldGraphicsDriverConfig = "";
        if (newGraphicsDriverConfig == null) newGraphicsDriverConfig = "";
        if (oldGraphicsDriverConfig.equals(newGraphicsDriverConfig)) return false;

        KeyValueSet oldConfig = new KeyValueSet(oldGraphicsDriverConfig);
        KeyValueSet newConfig = new KeyValueSet(newGraphicsDriverConfig);
        String oldMode = configMode(oldConfig);
        String newMode = configMode(newConfig);
        if (!oldMode.equals(newMode)) return true;
        if (oldMode.equals(DRIVER_PANVK)) {
            return !oldConfig.get("panvkDriver", oldConfig.get("adrenotoolsDriver", ""))
                .equals(newConfig.get("panvkDriver", newConfig.get("adrenotoolsDriver", "")));
        }
        if (oldMode.equals(DRIVER_ADRENOTOOLS)) {
            return !oldConfig.get("adrenotoolsDriver", "").equals(newConfig.get("adrenotoolsDriver", ""));
        }
        return false;
    }

    private static String configMode(KeyValueSet config) {
        String mode = config.get("vortekDriver", "");
        if (mode.equals(DRIVER_ADRENOTOOLS) || mode.equals(DRIVER_PANVK) || mode.equals(DRIVER_SYSTEM)) return mode;
        String driver = config.get("adrenotoolsDriver", "");
        if (driver.isEmpty() || driver.equalsIgnoreCase("System")) return DRIVER_SYSTEM;
        // Legacy configs cannot be classified without a Context; treating
        // them as adrenotools keeps the driver comparison below meaningful.
        return DRIVER_ADRENOTOOLS;
    }
}
