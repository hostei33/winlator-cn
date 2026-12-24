package com.winlator.core;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Log;

import com.winlator.core.GeneralComponents.Type;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Adrenotools drivers that carry a PanVK ICD (e.g. FristOneRR Panvk-Mali-G57).
 * They are installed through the regular ADRENOTOOLS_DRIVER slot, but only the
 * PanVK renderer may load them: Vortek's driver list filters them out and this
 * class decides what the PanVK dialog offers.
 */
public abstract class PanvkDriver {
    /**
     * PanVK packages shipped inside the apk, seeded as regular adrenotools
     * drivers so the PanVK dialog offers them next to user-imported packages:
     * <ul>
     *   <li>FristOneRR 4.0.1 (Mesa 27.0.0) — validated on Mali-G57 (Valhall v9)
     *       and listed by the FristOneRR repo for G57/G68/G77/G78 and
     *       G52/G76/G71/G72 (Bifrost). Its CSF (G610/G710/G720/G925) entry is
     *       still beta, so those GPUs fall through to the upstream package.</li>
     *   <li>Upstream Mesa 26.3.1 build with the Android kbase layer — one
     *       universal package for Mali v6 to v14 (JM and CSF), so it is the
     *       default for every Mali GPU the FristOneRR package does not cover.</li>
     * </ul>
     */
    public static final String BUNDLED_DRIVER_NAME = "Mesa PanVK 26.3 Upstream";
    public static final String BUNDLED_FRISTONE_DRIVER_NAME = "FristOneRR v4.0.1 (Mesa 27.0.0)";

    private static final String BUNDLED_DRIVER_LIBRARY = "libvulkan_panfrost.so";
    private static final String BUNDLED_DRIVER_MARKER = ".asset-version";
    private static final Object BUNDLED_DRIVER_LOCK = new Object();

    private static final class BundledDriver {
        final String name;
        final String asset;
        // Bump whenever the packaged asset changes; the matching marker makes
        // the seeding idempotent and refreshes the extracted copy.
        final String version;

        BundledDriver(String name, String asset, String version) {
            this.name = name;
            this.asset = asset;
            this.version = version;
        }
    }

    private static final BundledDriver BUNDLED_UPSTREAM = new BundledDriver(
        BUNDLED_DRIVER_NAME, "graphics_driver/panvk-mesa-26.3.1.tzst", "26.3.1-universal-1");
    private static final BundledDriver BUNDLED_FRISTONE = new BundledDriver(
        BUNDLED_FRISTONE_DRIVER_NAME, "graphics_driver/panvk-fristone-v4.0.1.tzst", "FristOneRR-4.0.1");

    private static final BundledDriver[] BUNDLED_DRIVERS = {
        BUNDLED_UPSTREAM, BUNDLED_FRISTONE
    };

    // Packages this apk seeded in an earlier release. They are deleted on
    // upgrade only when the marker proves they came from the apk, so a
    // user-imported package that happens to share the directory name stays.
    private static final BundledDriver[] RETIRED_BUNDLED_DRIVERS = {
        new BundledDriver("PanVK-FristOneRR-V.3.7.0", null, "FristOneRR-3.7.0"),
        new BundledDriver("PanVK-FristOneRR-V.3.5", null, "FristOneRR-3.5")
    };

    // GPU families the FristOneRR repo declares supported (Valhall v9 + older
    // Bifrost). Its CSF entry (G610/G710...) is still beta, so those fall
    // through to the upstream Mesa build by default.
    private static final List<String> FRISTONE_MODELS = java.util.Arrays.asList(
        "G57", "G68", "G77", "G78", "G52", "G76", "G71", "G72");

    private static final String[] HOST_ENV_KEYS = {
        "PANVK_HEAP_MB",
        "PANVK_TILER_HEAP_MB",
        "PANVK_POLY_HEAP_MB",
        "PANVK_STENCIL_LATE",
        "PANVK_TRACE",
        "PANVK_ATOM_STRIDE",
        "FRR_T269_COPYGFX"
    };

    /**
     * Host-side FristOneRR wrapper (Mesa 24.2.5 based ICD) shipped in jniLibs.
     * It loads the selected PanVK package through its own adrenotools copy;
     * the variables below tell the native loader to dlopen the wrapper
     * directly and hand the package to it.
     */
    public static final String WRAPPER_LIBRARY_NAME = "libvulkan_wrapper.so";
    private static final String[] WRAPPER_ENV_KEYS = {
        "VORTEK_WRAPPER_DRIVER_DIR",
        "VORTEK_WRAPPER_DRIVER_NAME"
    };

    public static boolean hasWrapper(Context context) {
        return getWrapperLibraryPath(context) != null;
    }

    public static String getWrapperLibraryPath(Context context) {
        if (context == null) return null;
        String nativeLibraryDir = context.getApplicationInfo().nativeLibraryDir;
        if (nativeLibraryDir == null) return null;
        File wrapper = new File(nativeLibraryDir, WRAPPER_LIBRARY_NAME);
        return wrapper.isFile() ? wrapper.getPath() : null;
    }

    public static void applyWrapperHostEnvironment(String driverDir, String driverName) {
        clearWrapperHostEnvironment();
        if (driverDir == null || driverName == null || driverDir.isEmpty() || driverName.isEmpty()) return;
        setEnv(WRAPPER_ENV_KEYS[0], driverDir.endsWith("/") ? driverDir : driverDir + "/");
        setEnv(WRAPPER_ENV_KEYS[1], driverName);
    }

    public static void clearWrapperHostEnvironment() {
        for (String key : WRAPPER_ENV_KEYS) {
            try {
                Os.unsetenv(key);
            }
            catch (ErrnoException ignored) {}
        }
    }

    public static boolean isPanvkDriver(Context context, String driverName) {
        if (driverName == null) return false;
        String name = driverName.trim();
        if (name.isEmpty() || name.equalsIgnoreCase("System")) return false;

        File dir = new File(GeneralComponents.getComponentDir(Type.ADRENOTOOLS_DRIVER, context), name);
        if (!dir.isDirectory()) return false;

        JSONObject meta = readMeta(dir);
        if (meta != null) {
            String descriptor = meta.optString("name", "") + " "
                + meta.optString("title", "") + " "
                + meta.optString("libraryName", "");
            if (containsPanvkToken(descriptor)) return true;
        }

        if (findPanvkLibrary(dir, 0) != null) return true;
        return containsPanvkToken(name);
    }

    public static ArrayList<String> getInstalledDrivers(Context context) {
        ensureBundledDriver(context);
        ArrayList<String> result = new ArrayList<>();
        for (String name : GeneralComponents.getInstalledComponentNames(Type.ADRENOTOOLS_DRIVER, context)) {
            if (isPanvkDriver(context, name)) result.add(name);
        }
        Collections.sort(result, String.CASE_INSENSITIVE_ORDER);
        return result;
    }

    /**
     * Extracts every bundled PanVK package into the adrenotools driver
     * directory once per asset version. Safe to call from UI or renderer
     * threads: each extraction is guarded and skipped entirely in steady
     * state by a marker file inside the driver directory.
     */
    public static void ensureBundledDriver(Context context) {
        if (context == null) return;
        synchronized (BUNDLED_DRIVER_LOCK) {
            for (BundledDriver retired : RETIRED_BUNDLED_DRIVERS) removeRetiredDriver(context, retired);
            for (BundledDriver bundled : BUNDLED_DRIVERS) seedBundledDriver(context, bundled);
        }
    }

    /** True when the package was seeded by this apk and can be restored automatically. */
    public static boolean isSeededBundledDriver(Context context, String driverName) {
        if (context == null || driverName == null) return false;
        for (BundledDriver bundled : BUNDLED_DRIVERS) {
            if (!bundled.name.equals(driverName)) continue;
            File driverDir = new File(GeneralComponents.getComponentDir(Type.ADRENOTOOLS_DRIVER, context), bundled.name);
            return new File(driverDir, BUNDLED_DRIVER_MARKER).isFile();
        }
        return false;
    }

    private static void removeRetiredDriver(Context context, BundledDriver retired) {
        File driverDir = new File(GeneralComponents.getComponentDir(Type.ADRENOTOOLS_DRIVER, context), retired.name);
        File marker = new File(driverDir, BUNDLED_DRIVER_MARKER);
        if (!marker.isFile()) return;
        try {
            if (!retired.version.equals(FileUtils.readString(marker).trim())) return;
        }
        catch (Exception ignored) {
            return;
        }
        FileUtils.delete(driverDir);
        Log.i("PanVK", "Removed retired bundled driver " + retired.name);
    }

    private static void seedBundledDriver(Context context, BundledDriver bundled) {
        File componentDir = GeneralComponents.getComponentDir(Type.ADRENOTOOLS_DRIVER, context);
        File driverDir = new File(componentDir, bundled.name);
        File marker = new File(driverDir, BUNDLED_DRIVER_MARKER);
        if (marker.isFile()) {
            try {
                if (bundled.version.equals(FileUtils.readString(marker).trim())) return;
            }
            catch (Exception ignored) {}
        }

        File tempDir = new File(context.getCacheDir(), "panvk_bundled_" + bundled.name.hashCode() + "_" + System.currentTimeMillis());
        FileUtils.delete(tempDir);
        if (!tempDir.mkdirs()) return;

        boolean extracted = TarCompressorUtils.extract(TarCompressorUtils.Type.ZSTD,
            context, bundled.asset, tempDir);
        File library = new File(tempDir, BUNDLED_DRIVER_LIBRARY);
        if (!extracted || !library.isFile() || !new File(tempDir, "meta.json").isFile()) {
            Log.e("PanVK", "Bundled PanVK asset missing or invalid: " + bundled.asset);
            FileUtils.delete(tempDir);
            return;
        }

        if (driverDir.exists() && !marker.isFile()) {
            // A user-imported package already owns this name; keep it.
            Log.w("PanVK", "Not seeding bundled driver, user package exists: " + driverDir);
            FileUtils.delete(tempDir);
            return;
        }

        File staging = new File(componentDir, bundled.name + ".staging");
        FileUtils.delete(staging);
        if (!tempDir.renameTo(staging)) {
            FileUtils.copy(tempDir, staging);
            FileUtils.delete(tempDir);
        }
        FileUtils.writeString(new File(staging, BUNDLED_DRIVER_MARKER), bundled.version);

        if (driverDir.exists()) FileUtils.delete(driverDir);
        if (!staging.renameTo(driverDir)) {
            FileUtils.copy(staging, driverDir);
            FileUtils.delete(staging);
        }
        Log.i("PanVK", "Seeded bundled driver " + bundled.name + " (" + bundled.version + ")");
    }

    public static String getDefaultDriver(Context context) {
        List<String> drivers = getInstalledDrivers(context);
        // A driver the user installed wins whenever it is loadable, so seeding
        // the bundled packages cannot silently re-target existing setups.
        for (String driver : drivers) {
            if (!isSeededBundledDriver(context, driver) && isLoadable(context, driver)) return driver;
        }
        // Fresh selection: pick the bundled package matching the device GPU.
        String preferred = getPreferredBundledDriverName(context);
        if (preferred != null && drivers.contains(preferred) && isLoadable(context, preferred)) return preferred;
        for (BundledDriver bundled : BUNDLED_DRIVERS) {
            if (drivers.contains(bundled.name) && isLoadable(context, bundled.name)) return bundled.name;
        }
        for (String driver : drivers) {
            if (isLoadable(context, driver)) return driver;
        }
        return drivers.isEmpty() ? null : drivers.get(0);
    }

    /**
     * Bundled driver for the detected GPU: FristOneRR for the Mali families
     * its repo lists as stable, upstream Mesa for any other Mali GPU
     * (including the CSF series, where FristOneRR is still beta) and as the
     * generic fallback.
     */
    public static String getPreferredBundledDriverName(Context context) {
        String model = getMaliGpuModel(context);
        if (model == null) return BUNDLED_DRIVER_NAME;
        if (FRISTONE_MODELS.contains(model)) return BUNDLED_FRISTONE_DRIVER_NAME;
        return BUNDLED_DRIVER_NAME;
    }

    /** "Mali-G57 MC2" -> "G57"; null when the renderer is not a Mali GPU. */
    public static String getMaliGpuModel(Context context) {
        String renderer = GPUHelper.glGetRenderer(context);
        if (renderer == null || renderer.isEmpty()) return null;
        java.util.regex.Matcher matcher =
            java.util.regex.Pattern.compile("Mali-G(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE)
                .matcher(renderer);
        return matcher.find() ? "G" + matcher.group(1) : null;
    }

    /** True for the driver packages seeded from the apk (not removable). */
    public static boolean isBundledDriverName(String driverName) {
        for (BundledDriver bundled : BUNDLED_DRIVERS) {
            if (bundled.name.equals(driverName)) return true;
        }
        return false;
    }

    public static String getFirstLoadableDriver(Context context, String exclude) {
        for (String driver : getInstalledDrivers(context)) {
            if (!driver.equals(exclude) && isLoadable(context, driver)) return driver;
        }
        return null;
    }

    public static String getLibraryPath(Context context, String driverName) {
        if (driverName == null || driverName.trim().isEmpty()) return null;
        File dir = getDriverDir(context, driverName);
        if (dir == null) return null;

        JSONObject meta = readMeta(dir);
        if (meta != null) {
            String libraryName = meta.optString("libraryName", "");
            if (isPanvkLibraryName(libraryName)) {
                File file = new File(dir, libraryName);
                if (file.isFile()) return file.getPath();
            }
        }

        File library = findPanvkLibrary(dir, 0);
        return library != null ? library.getPath() : null;
    }

    /**
     * Dependency names a driver package must satisfy before adrenotools can
     * dlopen it. The custom-driver namespace only sees the driver directory,
     * the app's native library directory and the inherited system namespace,
     * so e.g. a Termux-built package needing libz.so.1 fails inside
     * hook_impl and silently falls back to the system Mali driver.
     */
    public static List<String> getMissingLibraries(Context context, String driverName) {
        ArrayList<String> missing = new ArrayList<>();
        File driverDir = getDriverDir(context, driverName);
        String libraryPath = getLibraryPath(context, driverName);
        if (driverDir == null || libraryPath == null) return missing;

        String nativeLibraryDir = context.getApplicationInfo().nativeLibraryDir;
        for (String needed : readNeededLibraries(new File(libraryPath))) {
            if (!isLibraryResolvable(needed, driverDir, nativeLibraryDir)) missing.add(needed);
        }
        return missing;
    }

    public static boolean isLoadable(Context context, String driverName) {
        return getLibraryPath(context, driverName) != null
            && getMissingLibraries(context, driverName).isEmpty();
    }

    public static boolean hasLoadableDriver(Context context) {
        for (String driver : getInstalledDrivers(context)) {
            if (isLoadable(context, driver)) return true;
        }
        return false;
    }

    private static File getDriverDir(Context context, String driverName) {
        if (driverName == null || driverName.trim().isEmpty()) return null;
        File dir = new File(GeneralComponents.getComponentDir(Type.ADRENOTOOLS_DRIVER, context), driverName.trim());
        return dir.isDirectory() ? dir : null;
    }

    private static boolean isLibraryResolvable(String library, File driverDir, String nativeLibraryDir) {
        if (library == null || library.isEmpty() || library.contains("/")) return true;
        if (new File(driverDir, library).isFile()) return true;
        if (nativeLibraryDir != null && new File(nativeLibraryDir, library).isFile()) return true;
        for (String dir : SYSTEM_LIBRARY_DIRS) {
            if (new File(dir, library).isFile()) return true;
        }
        return SYSTEM_LIBRARIES.contains(library);
    }

    private static final String[] SYSTEM_LIBRARY_DIRS = {
        "/system/lib64", "/system/lib",
        "/system_ext/lib64", "/system_ext/lib",
        "/vendor/lib64", "/vendor/lib",
        "/product/lib64", "/product/lib",
        "/odm/lib64", "/odm/lib",
        "/apex/com.android.runtime/lib64/bionic", "/apex/com.android.runtime/lib/bionic"
    };

    private static final List<String> SYSTEM_LIBRARIES = java.util.Arrays.asList(
        "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so", "libstdc++.so",
        "libandroid.so", "libjnigraphics.so", "libEGL.so", "libGLESv2.so",
        "libGLESv3.so", "libOpenSLES.so", "libOpenMAXAL.so", "libvulkan.so",
        "libnativewindow.so", "libsync.so", "libhardware.so", "libneuralnetworks.so"
    );

    private static List<String> readNeededLibraries(File file) {
        ArrayList<String> needed = new ArrayList<>();
        if (file == null || !file.isFile()) return needed;

        try (RandomAccessFile raf = new RandomAccessFile(file, "r")) {
            if (raf.length() < 64) return needed;
            byte[] header = new byte[64];
            raf.readFully(header);
            // ELF64 little-endian (all arm64 adrenotools packages); anything
            // else is left unvalidated rather than reported as broken.
            if (header[0] != 0x7F || header[1] != 'E' || header[2] != 'L' || header[3] != 'F'
                || header[4] != 2 || header[5] != 1) return needed;

            long phoff = readU64(header, 0x20);
            int phentsize = readU16(header, 0x36);
            int phnum = readU16(header, 0x38);
            if (phoff <= 0 || phentsize < 56 || phentsize > 4096 || phnum <= 0 || phnum > 2048) return needed;

            byte[] phdrs = readAt(raf, phoff, phentsize * phnum);
            if (phdrs.length < phentsize * phnum) return needed;

            long dynamicOffset = -1;
            long dynamicSize = 0;
            long[] loadVaddr = new long[phnum];
            long[] loadOffset = new long[phnum];
            long[] loadSize = new long[phnum];
            int loadCount = 0;

            for (int i = 0; i < phnum; i++) {
                int base = i * phentsize;
                int type = (int)readU32(phdrs, base);
                long offset = readU64(phdrs, base + 8);
                long vaddr = readU64(phdrs, base + 16);
                long fileSize = readU64(phdrs, base + 32);
                if (type == 1) {
                    loadVaddr[loadCount] = vaddr;
                    loadOffset[loadCount] = offset;
                    loadSize[loadCount] = fileSize;
                    loadCount++;
                }
                else if (type == 2) {
                    dynamicOffset = offset;
                    dynamicSize = fileSize;
                }
            }
            if (dynamicOffset < 0) return needed;

            int dynamicLength = (int)Math.min(Math.max(dynamicSize, 16), 64 * 1024);
            byte[] dynamic = readAt(raf, dynamicOffset, dynamicLength);
            long strtabVaddr = -1;
            long strtabSize = 0;
            ArrayList<Long> neededOffsets = new ArrayList<>();
            for (int i = 0; i + 16 <= dynamic.length; i += 16) {
                long tag = readU64(dynamic, i);
                long value = readU64(dynamic, i + 8);
                if (tag == 0) break;
                if (tag == 1) neededOffsets.add(value);
                else if (tag == 5) strtabVaddr = value;
                else if (tag == 10) strtabSize = value;
            }
            if (strtabVaddr < 0 || neededOffsets.isEmpty()) return needed;

            long strtabOffset = -1;
            for (int i = 0; i < loadCount; i++) {
                if (strtabVaddr >= loadVaddr[i] && strtabVaddr < loadVaddr[i] + loadSize[i]) {
                    strtabOffset = loadOffset[i] + (strtabVaddr - loadVaddr[i]);
                    break;
                }
            }
            if (strtabOffset < 0) return needed;

            int strtabLength = (int)Math.min(strtabSize > 0 ? strtabSize : 64 * 1024, 1024 * 1024);
            byte[] strtab = readAt(raf, strtabOffset, strtabLength);
            for (long entry : neededOffsets) {
                if (entry < 0 || entry >= strtab.length) continue;
                int start = (int)entry;
                int end = start;
                while (end < strtab.length && strtab[end] != 0) end++;
                if (end > start) needed.add(new String(strtab, start, end - start, StandardCharsets.UTF_8));
            }
        }
        catch (Exception ignored) {}

        return needed;
    }

    private static byte[] readAt(RandomAccessFile raf, long offset, int length) throws java.io.IOException {
        if (offset < 0 || length <= 0 || offset >= raf.length()) return new byte[0];
        int available = (int)Math.min(length, raf.length() - offset);
        byte[] data = new byte[available];
        raf.seek(offset);
        raf.readFully(data);
        return data;
    }

    private static int readU16(byte[] data, int offset) {
        return (data[offset] & 0xFF) | ((data[offset + 1] & 0xFF) << 8);
    }

    private static long readU32(byte[] data, int offset) {
        return (data[offset] & 0xFFL) | ((data[offset + 1] & 0xFFL) << 8)
            | ((data[offset + 2] & 0xFFL) << 16) | ((data[offset + 3] & 0xFFL) << 24);
    }

    private static long readU64(byte[] data, int offset) {
        return (data[offset] & 0xFFL) | ((data[offset + 1] & 0xFFL) << 8)
            | ((data[offset + 2] & 0xFFL) << 16) | ((data[offset + 3] & 0xFFL) << 24)
            | ((data[offset + 4] & 0xFFL) << 32) | ((data[offset + 5] & 0xFFL) << 40)
            | ((data[offset + 6] & 0xFFL) << 48) | ((data[offset + 7] & 0xFFL) << 56);
    }

    /**
     * Applies the driver's PANVK_* knobs to the host process. The app process
     * outlives a container session, so every key is cleared first: an "Auto"
     * selection must restore the driver defaults instead of inheriting the
     * value of a previous launch.
     */
    public static void applyHostEnvironment(String heapMb, String tilerHeapMb, String polyHeapMb,
                                            boolean stencilLate, boolean trace, boolean atomStride) {
        clearHostEnvironment();

        setIfInRange("PANVK_HEAP_MB", heapMb, 256, 16384);
        setIfInRange("PANVK_TILER_HEAP_MB", tilerHeapMb, 16, 2048);
        setIfInRange("PANVK_POLY_HEAP_MB", polyHeapMb, 4, 512);
        if (stencilLate) setEnv("PANVK_STENCIL_LATE", "1");
        if (trace) setEnv("PANVK_TRACE", "1");
        // Exynos 2100/1380 (Mali-G78/G68) need a 56-byte atom stride; the
        // FristOneRR README lists this for the Galaxy S21 and A54.
        if (atomStride) setEnv("PANVK_ATOM_STRIDE", "56");
        // FristOneRR 4.x schedules vkCmdCopyImage (used by Vortek's
        // swapchain offscreen -> window AHB copy) as a compute-only job.
        // On Mali-G57/JM that intermittently races with the tiled render
        // job, leaving black/garbled tile bands. COPYGFX=1 runs the copy as a
        // graphics-pipeline job on the tiler chain, which is synchronized
        // correctly. Ignored by other drivers.
        setEnv("FRR_T269_COPYGFX", "1");
    }

    public static void clearHostEnvironment() {
        for (String key : HOST_ENV_KEYS) {
            try {
                Os.unsetenv(key);
            }
            catch (ErrnoException ignored) {}
        }
    }

    private static void setIfInRange(String key, String value, int min, int max) {
        if (value == null || value.isEmpty()) return;
        try {
            int number = Integer.parseInt(value.trim());
            if (number >= min && number <= max) setEnv(key, String.valueOf(number));
        }
        catch (NumberFormatException ignored) {}
    }

    private static void setEnv(String key, String value) {
        try {
            Os.setenv(key, value, true);
        }
        catch (ErrnoException ignored) {}
    }

    private static JSONObject readMeta(File dir) {
        String[] names = {"meta.json", "manifest.json", "driver.json"};
        for (String name : names) {
            File file = new File(dir, name);
            if (!file.isFile()) continue;
            try {
                return new JSONObject(FileUtils.readString(file));
            }
            catch (Exception ignored) {}
        }
        return null;
    }

    private static File findPanvkLibrary(File dir, int depth) {
        if (depth > 3) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;

        for (File file : files) {
            if (file.isFile() && isPanvkLibraryName(file.getName())) return file;
        }
        for (File file : files) {
            if (file.isDirectory()) {
                File result = findPanvkLibrary(file, depth + 1);
                if (result != null) return result;
            }
        }
        return null;
    }

    private static boolean isPanvkLibraryName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ENGLISH);
        return lower.endsWith(".so") && (lower.contains("panvk") || lower.contains("panfrost"));
    }

    private static boolean containsPanvkToken(String text) {
        if (text == null) return false;
        String lower = text.toLowerCase(Locale.ENGLISH);
        return lower.contains("panvk") || lower.contains("panfrost");
    }
}
