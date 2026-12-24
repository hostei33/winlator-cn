package com.winlator.core;

import android.content.Context;

import com.winlator.container.GraphicsDrivers;
import com.winlator.contentdialog.VortekConfigDialog;

import java.util.Locale;

public abstract class DefaultVersion {
    public static final String BOX64 = "0.4.5";
    public static final String TURNIP = "26.2.0";
    public static final String VORTEK = "3.0";
    public static final String ZINK = "22.2.5";
    public static final String VIRGL = "23.1.9";
    public static final String GLADIO = "1.2";
    public static final String D7VK = "2.5";
    public static final String D8VK = "1.0";
    public static final String VKD3D = "2.14.1";
    public static final String WINED3D = WineInfo.MAIN_WINE_VERSION;
    public static final String CNC_DDRAW = "7.1";
    public static final String SOUNDFONT = "SONiVOX-EAS-GM-Wavetable";
    public static final String MINOR_DXVK = "1.12.0-sarek";
    public static final String MAJOR_DXVK = "2.4.1";

    public static String DXVK() {
        return DXVK(null);
    }

    public static String DXVK(String vulkanDriver) {
        int vkApiVersion = 0;
        if (vulkanDriver != null && vulkanDriver.equals(GraphicsDrivers.VORTEK)) vkApiVersion = GPUHelper.vkGetApiVersion();
        return vulkanDriver == null || vulkanDriver.equals(GraphicsDrivers.TURNIP) || vkApiVersion >= GPUHelper.vkMakeVersion(1, 3, 0) ? MAJOR_DXVK : MINOR_DXVK;
    }

    /**
     * Default DXVK for a Vortek/PanVK session. PanVK runs through the Vortek
     * slot, so the plain DXVK(vulkanDriver) overload only probes the system
     * Mali Vulkan version and would pick DXVK 1.x on devices whose stock
     * driver is Vulkan 1.1 even though PanVK provides Vulkan 1.3. If no
     * PanVK package is loadable the renderer falls back to the system driver,
     * which keeps the 1.x default.
     */
    public static String DXVK(Context context, String vulkanDriver, String graphicsDriverConfig) {
        if (context != null && GraphicsDrivers.VORTEK.equals(vulkanDriver)) {
            KeyValueSet config = new KeyValueSet(graphicsDriverConfig != null ? graphicsDriverConfig : "");
            if (VortekConfigDialog.DRIVER_PANVK.equals(VortekConfigDialog.resolveDriverMode(context, config))) {
                return PanvkDriver.hasLoadableDriver(context) ? MAJOR_DXVK : MINOR_DXVK;
            }
        }
        return DXVK(vulkanDriver);
    }

    public static String valueOf(String name) {
        switch (name.toUpperCase(Locale.ENGLISH)) {
            case "BOX64": return BOX64;
            case "TURNIP": return TURNIP;
            case "VORTEK": return VORTEK;
            case "ZINK": return ZINK;
            case "VIRGL": return VIRGL;
            case "GLADIO": return GLADIO;
            case "D7VK": return D7VK;
            case "D8VK": return D8VK;
            case "VKD3D": return VKD3D;
            case "WINED3D": return WINED3D;
            case "CNC_DDRAW": return CNC_DDRAW;
            case "SOUNDFONT": return SOUNDFONT;
            default: return "0.0";
        }
    }
}
