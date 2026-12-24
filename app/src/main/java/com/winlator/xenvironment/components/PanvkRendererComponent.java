package com.winlator.xenvironment.components;

import android.content.Context;
import android.text.TextUtils;
import android.util.Log;

import com.winlator.R;
import com.winlator.contentdialog.VortekConfigDialog;
import com.winlator.core.KeyValueSet;
import com.winlator.core.PanvkDriver;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xserver.XServer;

import java.util.List;

/**
 * PanVK renderer: Vortek's socket transport plus guest ICD, with a PanVK
 * adrenotools driver loaded host-side. The FristOneRR wrapper's behaviour
 * (extension mask and wait-semaphore handling) is implemented by the native
 * vortekrenderer itself, so no guest-side wrapper is involved.
 */
public class PanvkRendererComponent extends VortekRendererComponent {
    public static class Options extends VortekRendererComponent.Options {
        public String heapMb = "";
        public String tilerHeapMb = "";
        public String polyHeapMb = "";
        public boolean stencilLate;
        public boolean trace;
        public boolean atomStride;
        public String activeDriverName;
        public String wrapperDriverDir;
        public String wrapperDriverName;
        public String loadWarning;
        public String loadError;

        public static Options fromKeyValueSet(Context context, KeyValueSet config) {
            // A container started right after an app update may reference the
            // bundled driver before any dialog had a chance to seed it.
            PanvkDriver.ensureBundledDriver(context);

            Options options = new Options();
            if (config != null && !config.isEmpty()) {
                // Base Vortek options (fps cap, present mode, memory type,
                // cache/memory limits, extension mask) are shared with the
                // PanVK renderer and must be parsed here too: this parser
                // builds its own Options instead of delegating to the base
                // one, and silently dropping them made the Vortek/PanVK
                // dialog settings ineffective in PanVK mode.
                String exposedDeviceExtensions = config.get("exposedDeviceExtensions", "all");
                if (!exposedDeviceExtensions.isEmpty() && !exposedDeviceExtensions.equals("all")) {
                    options.exposedDeviceExtensions = exposedDeviceExtensions.split("[:|]");
                }
                String vkMaxVersion = config.get("vkMaxVersion", VortekConfigDialog.DEFAULT_VK_MAX_VERSION);
                if (!vkMaxVersion.equals(VortekConfigDialog.DEFAULT_VK_MAX_VERSION)) {
                    String[] parts = vkMaxVersion.split("\\.");
                    options.vkMaxVersion = com.winlator.core.GPUHelper.vkMakeVersion(
                        Integer.parseInt(parts[0]), Integer.parseInt(parts[1]), 128);
                }
                options.maxDeviceMemory = (short)config.getInt("maxDeviceMemory");
                options.imageCacheSize = (short)config.getInt("imageCacheSize", VortekRendererComponent.IMAGE_CACHE_SIZE);
                options.resourceMemoryType = (byte)config.getInt("resourceMemoryType");
                options.presentMode = (byte)config.getInt("presentMode", VortekConfigDialog.DEFAULT_PRESENT_MODE.ordinal());
                options.maxFramerate = (short)config.getInt("framerate");
                options.asyncPipelineCreation = config.getBoolean("asyncPipelineCreation");

                options.heapMb = config.get("heapMb");
                options.tilerHeapMb = config.get("tilerHeapMb");
                options.polyHeapMb = config.get("polyHeapMb");
                options.stencilLate = config.getBoolean("stencilLate");
                options.trace = config.getBoolean("trace");
                options.atomStride = config.getBoolean("atomStride");
                options.fristoneWrapper = config.getBoolean("fristoneWrapper");
            }

            String driverName = config != null ? VortekConfigDialog.getPanvkDriverName(context, config) : "";
            if (driverName == null) driverName = "";
            if (driverName.isEmpty() || !PanvkDriver.isPanvkDriver(context, driverName)) {
                // PanVK with the system driver is just Vortek, and a container
                // switched over from Vortek may still name a Turnip driver.
                // Use the driver the dialog offers first instead.
                String defaultDriver = PanvkDriver.getDefaultDriver(context);
                if (defaultDriver != null) {
                    if (!driverName.isEmpty()) {
                        Log.i("PanVK", "Ignoring non-PanVK driver \"" + driverName + "\"");
                    }
                    driverName = defaultDriver;
                    Log.i("PanVK", "No usable PanVK driver selected; defaulting to " + driverName);
                }
                else {
                    driverName = "";
                }
            }

            if (!driverName.isEmpty()) {
                if (PanvkDriver.getLibraryPath(context, driverName) == null) {
                    options.loadError = context.getString(R.string.panvk_driver_library_missing, driverName);
                    driverName = "";
                }
                else {
                    // Adrenotools cannot load a package whose DT_NEEDED entries
                    // are absent from the driver dir/app libs/system namespace;
                    // hook_impl would fall back to the system Mali driver and the
                    // PanVK selection would silently behave like Vortek.
                    List<String> missing = PanvkDriver.getMissingLibraries(context, driverName);
                    if (!missing.isEmpty()) {
                        String missingText = TextUtils.join(", ", missing);
                        String fallback = PanvkDriver.getFirstLoadableDriver(context, driverName);
                        if (fallback != null) {
                            options.loadWarning = context.getString(R.string.panvk_driver_auto_switched,
                                driverName, missingText, fallback);
                            driverName = fallback;
                        }
                        else {
                            options.loadError = context.getString(R.string.panvk_driver_unloadable,
                                driverName, missingText);
                            driverName = "";
                        }
                    }
                }
            }
            else if (PanvkDriver.getInstalledDrivers(context).isEmpty()) {
                options.loadError = context.getString(R.string.panvk_driver_none);
            }

            if (!driverName.isEmpty()) options.activeDriverName = driverName;
            options.libvulkanPath = PanvkDriver.getLibraryPath(context, driverName);
            if (options.fristoneWrapper && options.libvulkanPath != null) {
                String wrapperPath = PanvkDriver.getWrapperLibraryPath(context);
                java.io.File driverFile = new java.io.File(options.libvulkanPath);
                if (wrapperPath != null && driverFile.getParentFile() != null) {
                    options.wrapperDriverDir = driverFile.getParentFile().getAbsolutePath();
                    options.wrapperDriverName = driverFile.getName();
                    options.libvulkanPath = wrapperPath;
                    Log.i("PanVK", "FristOneRR wrapper: " + wrapperPath + " -> "
                        + options.wrapperDriverDir + "/" + options.wrapperDriverName);
                }
                else {
                    Log.w("PanVK", "FristOneRR wrapper unavailable; using the stock PanVK path");
                    options.fristoneWrapper = false;
                }
            }
            else {
                options.fristoneWrapper = false;
            }
            if (options.libvulkanPath == null) {
                Log.w("PanVK", "No loadable PanVK driver (config=\"" + driverName
                    + "\"); falling back to the system Vulkan driver.");
            }
            else if (options.loadWarning != null) {
                Log.w("PanVK", options.loadWarning);
            }
            return options;
        }

        @Override
        public void applyHostEnvironment() {
            super.applyHostEnvironment();
            PanvkDriver.applyHostEnvironment(heapMb, tilerHeapMb, polyHeapMb, stencilLate, trace, atomStride);
            if (fristoneWrapper) {
                PanvkDriver.applyWrapperHostEnvironment(wrapperDriverDir, wrapperDriverName);
                Log.i("PanVK", "host env: FristOneRR wrapper driver=" + wrapperDriverName);
            }
            Log.i("PanVK", "host env: PANVK_HEAP_MB=" + heapMb
                + " PANVK_TILER_HEAP_MB=" + tilerHeapMb
                + " PANVK_POLY_HEAP_MB=" + polyHeapMb
                + " PANVK_STENCIL_LATE=" + (stencilLate ? "1" : "(default)")
                + " PANVK_TRACE=" + (trace ? "1" : "(default)")
                + " PANVK_ATOM_STRIDE=" + (atomStride ? "56" : "(default)"));
        }
    }

    public PanvkRendererComponent(XServer xServer, UnixSocketConfig socketConfig, Options options) {
        super(xServer, socketConfig, options);
        // PanVK cannot decode MTK's gralloc compression metadata and falls back
        // to a linear layout, so the composited window stays a static mosaic.
        // Requesting CPU access makes gralloc hand out an uncompressed buffer
        // that both PanVK and the GL compositor interpret the same way.
        forceLinearWindowBuffer = true;
    }
}
