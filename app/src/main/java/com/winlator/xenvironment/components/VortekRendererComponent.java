package com.winlator.xenvironment.components;

import android.content.Context;

import androidx.annotation.Keep;

import com.winlator.contentdialog.VortekConfigDialog;
import com.winlator.core.GeneralComponents;
import com.winlator.core.KeyValueSet;
import com.winlator.renderer.GPUImage;
import com.winlator.xconnector.ConnectedClient;
import com.winlator.xconnector.ConnectionHandler;
import com.winlator.xconnector.RequestHandler;
import com.winlator.xconnector.UnixSocketConfig;
import com.winlator.xconnector.XConnectorEpoll;
import com.winlator.xconnector.XInputStream;
import com.winlator.xenvironment.EnvironmentComponent;
import com.winlator.xserver.Drawable;
import com.winlator.xserver.Window;
import com.winlator.xserver.XServer;

import java.io.IOException;

public class VortekRendererComponent extends EnvironmentComponent implements ConnectionHandler, RequestHandler {
    private static final byte REQUEST_CODE_CREATE_CONTEXT = 1;
    private static final byte REQUEST_CODE_SEND_EXTRA_DATA = 2;
    public static final short IMAGE_CACHE_SIZE = 256;
    public static final int VK_MAX_VERSION = Options.DEFAULT_VK_MAX_VERSION;
    private final XServer xServer;
    private final UnixSocketConfig socketConfig;
    private XConnectorEpoll connector;
    private final Options options;
    protected boolean forceLinearWindowBuffer = false;

    static {
        System.loadLibrary("vortekrenderer");
    }

    public static class Options {
        // Kept local so parsing remains usable in JVM unit tests, which cannot
        // initialize GPUHelper (it loads the native winlator library).
        static final int DEFAULT_VK_MAX_VERSION = encodeVkMaxVersion(1, 3);
        public int vkMaxVersion = DEFAULT_VK_MAX_VERSION;
        public short maxDeviceMemory = 0;
        public short imageCacheSize = IMAGE_CACHE_SIZE;
        public byte resourceMemoryType = 0;
        public byte presentMode = (byte)VortekConfigDialog.DEFAULT_PRESENT_MODE.ordinal();
        public short maxFramerate = 0;
        public boolean asyncPipelineCreation = true;
        public boolean fristoneWrapper = false;
        public String[] exposedDeviceExtensions = null;
        public String libvulkanPath = null;

        static String[] parseExposedDeviceExtensions(KeyValueSet config) {
            if (config == null) return null;
            String exposedDeviceExtensions = config.get("exposedDeviceExtensions", "all");
            if (!exposedDeviceExtensions.isEmpty() && !exposedDeviceExtensions.equals("all")) {
                // Legacy Vortek configs stored "|" joined extension lists; keep
                // reading them so old containers do not collapse to one bogus
                // extension name after the colon-joined format became standard.
                return exposedDeviceExtensions.split("[:|]");
            }
            return null;
        }

        /**
         * Parses "major.minor" (the format the dialog stores). Also accepts the
         * legacy "13"/"14" strings written when StringUtils.parseNumber stripped
         * the dot, and never throws on malformed values.
         */
        static int parseVkMaxVersion(String value) {
            if (value == null || value.isEmpty()) return DEFAULT_VK_MAX_VERSION;
            String normalized = value.trim();
            if (normalized.indexOf('.') < 0 && normalized.length() == 2) {
                normalized = normalized.substring(0, 1) + "." + normalized.substring(1);
            }
            String[] parts = normalized.split("\\.");
            try {
                if (parts.length >= 2) {
                    return encodeVkMaxVersion(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
                }
            }
            catch (NumberFormatException ignored) {
            }
            return DEFAULT_VK_MAX_VERSION;
        }

        private static int encodeVkMaxVersion(int major, int minor) {
            return (major << 22) | (minor << 12) | 128;
        }

        public static Options fromKeyValueSet(Context context, KeyValueSet config) {
            if (config == null || config.isEmpty()) return new Options();

            Options options = new Options();
            options.exposedDeviceExtensions = parseExposedDeviceExtensions(config);
            options.vkMaxVersion = parseVkMaxVersion(config.get("vkMaxVersion", VortekConfigDialog.DEFAULT_VK_MAX_VERSION));

            options.maxDeviceMemory = (short)config.getInt("maxDeviceMemory");
            options.imageCacheSize = (short)config.getInt("imageCacheSize", VortekRendererComponent.IMAGE_CACHE_SIZE);
            options.resourceMemoryType = (byte)config.getInt("resourceMemoryType");
            options.presentMode = (byte)config.getInt("presentMode", VortekConfigDialog.DEFAULT_PRESENT_MODE.ordinal());
            options.maxFramerate = (short)config.getInt("framerate");
            options.asyncPipelineCreation = config.getBoolean("asyncPipelineCreation");

            // Only the Adrenotools driver mode loads a custom ICD; System asks
            // for the stock loader and PanVK is served by PanvkRendererComponent.
            if (VortekConfigDialog.DRIVER_ADRENOTOOLS.equals(VortekConfigDialog.resolveDriverMode(context, config))) {
                String adrenotoolsDriver = config.get("adrenotoolsDriver");
                options.libvulkanPath = GeneralComponents.getDefinitivePath(GeneralComponents.Type.ADRENOTOOLS_DRIVER, context, adrenotoolsDriver);
            }
            return options;
        }

        /** Renderer-specific host-process environment applied before the
         *  underlying Vulkan driver is opened. */
        public void applyHostEnvironment() {
            // A previous container in this process may have selected the
            // FristOneRR wrapper or PanVK knobs; never let those variables leak
            // into another renderer mode.
            com.winlator.core.PanvkDriver.clearWrapperHostEnvironment();
            com.winlator.core.PanvkDriver.clearHostEnvironment();
        }
    }

    public VortekRendererComponent(XServer xServer, UnixSocketConfig socketConfig, Options options) {
        this.xServer = xServer;
        this.socketConfig = socketConfig;
        this.options = options;

        String nativeLibraryDir = xServer.activity.getApplicationInfo().nativeLibraryDir;
        // Definitive config-side signal (logcat tag Vortek): null/empty/System
        // means the system Vulkan loader is used; a custom adrenotools path
        // (Turnip or another imported driver) means a custom .so was requested.
        android.util.Log.i("Vortek", "libvulkanPath=" + (options.libvulkanPath != null ? options.libvulkanPath : "(system)"));
        options.applyHostEnvironment();
        initVulkanWrapper(nativeLibraryDir, options.libvulkanPath);
    }

    @Override
    public void start() {
        if (connector != null) return;
        connector = new XConnectorEpoll(socketConfig, this, this);
        connector.setInitialInputBufferCapacity(8);
        connector.setInitialOutputBufferCapacity(0);
        connector.start();
    }

    @Override
    public void stop() {
        if (connector != null) {
            connector.destroy();
            connector = null;
        }
    }

    @Keep
    protected short getWindowWidth(int windowId) {
        Window window = xServer.windowManager.getWindow(windowId);
        return window != null ? window.getWidth() : 0;
    }

    @Keep
    protected short getWindowHeight(int windowId) {
        Window window = xServer.windowManager.getWindow(windowId);
        return window != null ? window.getHeight() : 0;
    }

    @Keep
    protected long getWindowHardwareBuffer(int windowId, boolean useHALPixelFormatBGRA8888) {
        Window window = xServer.windowManager.getWindow(windowId);
        if (window != null) {
            GPUImage texture = GPUImage.createOrObtain(xServer, window.getContent(), false, useHALPixelFormatBGRA8888, forceLinearWindowBuffer);
            return texture.getHardwareBufferPtr();
        }
        return 0;
    }

    @Keep
    protected boolean resizeWindow(int windowId, int width, int height) {
        if (width <= 0 || height <= 0 || width > 32767 || height > 32767) return false;
        Window window = xServer.windowManager.getWindow(windowId);
        if (window == null) return false;
        if (window.getWidth() == width && window.getHeight() == height) return true;
        try (com.winlator.xserver.XLock lock = xServer.lock(com.winlator.xserver.XServer.Lockable.WINDOW_MANAGER,
                                                            com.winlator.xserver.XServer.Lockable.DRAWABLE_MANAGER)) {
            xServer.windowManager.resizeWindow(window, (short)width, (short)height);
        }
        return true;
    }

    /** Minimum interval between MAILBOX copies into the single window AHB:
     *  slightly below one display period, so uncapped presents are throttled
     *  but a game presenting at the panel rate (60/90/120 Hz) is not treated
     *  as too fast and halved. */
    @Keep
    protected int getPresentIntervalMs() {
        float refreshRate = 60f;
        try {
            android.view.Display display = xServer.activity.getWindowManager().getDefaultDisplay();
            if (display != null && display.getRefreshRate() > 0) refreshRate = display.getRefreshRate();
        }
        catch (Exception ignored) {}
        int periodMs = (int)Math.floor(1000f / refreshRate);
        return Math.max(4, periodMs - 1);
    }

    @Keep
    protected void updateWindowContent(int windowId) {
        Window window = xServer.windowManager.getWindow(windowId);
        if (window != null) {
            Drawable drawable = window.getContent();
            synchronized (drawable.renderLock) {
                drawable.forceUpdate();
            }
        }
    }

    @Override
    public void handleConnectionShutdown(ConnectedClient client) {
        Object tag = client.getTag();
        if (tag instanceof Long) {
            // Clear the tag first. A client can reach this callback from both
            // handleExistingConnection() and killAllConnections()/killConnection(),
            // so the same connection may be shut down twice. Native destroy
            // releases the context, and a second call with the stale pointer is a
            // use-after-free that trips pthread_mutex_lock on a destroyed mutex.
            client.setTag(null);
            destroyVkContext((Long)tag);
        }
    }

    @Override
    public void handleNewConnection(ConnectedClient client) {}

    @Override
    public boolean handleRequest(ConnectedClient client) throws IOException {
        XInputStream inputStream = client.getInputStream();
        if (inputStream.available() < 8) return false;
        int requestCode = inputStream.readInt();
        int requestLength = inputStream.readInt();

        if (requestCode == REQUEST_CODE_CREATE_CONTEXT) {
            long contextPtr = createVkContext(client.fd, options);
            if (contextPtr > 0) {
                client.setTag(contextPtr);
            }
            else connector.killConnection(client);
        }
        else if (requestCode > Short.MAX_VALUE && (requestCode >> 16) == REQUEST_CODE_SEND_EXTRA_DATA) {
            int requestId = requestCode & 0xffff;
            Object tag = client.getTag();
            // The tag is cleared once the context is torn down, so a request that
            // races the shutdown must not be forwarded to a released pointer.
            if (!(tag instanceof Long)) return false;
            boolean success = handleExtraDataRequest((Long)tag, requestId, requestLength);
            if (!success) throw new IOException("Failed to handle extra data request.");
        }

        return true;
    }

    private native long createVkContext(int clientFd, Options options);

    private native void destroyVkContext(long contextPtr);

    private native void initVulkanWrapper(String nativeLibraryDir, String libvulkanPath);

    private native boolean handleExtraDataRequest(long contextPtr, int requestCode, int requestLength);
}
