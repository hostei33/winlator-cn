package com.winlator.xenvironment.components;

import com.winlator.container.GraphicsDrivers;
import com.winlator.core.KeyValueSet;

import org.junit.Test;
import static org.junit.Assert.*;

// Goal: verify exposedDeviceExtensions splits on ":" to match VortekConfigDialog and
// GraphicsDrivers.parseConfigs. Method: parse colon-joined, single, default, empty, and
// null configs directly and through GraphicsDrivers.parseConfigs.
public class VortekOptionsTest {
    @Test public void colonJoinedExtensionsSplitIntoIndividualNames() {
        KeyValueSet config = new KeyValueSet(
                "vkMaxVersion=1.3,exposedDeviceExtensions=VK_KHR_swapchain:VK_KHR_maintenance1");
        assertArrayEquals(
                new String[]{"VK_KHR_swapchain", "VK_KHR_maintenance1"},
                VortekRendererComponent.Options.parseExposedDeviceExtensions(config));
    }

    @Test public void legacyPipeJoinedExtensionsStillSplit() {
        KeyValueSet config = new KeyValueSet(
                "vkMaxVersion=1.3,exposedDeviceExtensions=VK_KHR_swapchain|VK_EXT_debug_utils");
        assertArrayEquals(
                new String[]{"VK_KHR_swapchain", "VK_EXT_debug_utils"},
                VortekRendererComponent.Options.parseExposedDeviceExtensions(config));
    }

    @Test public void combinedDriverConfigKeepsOnlyVulkanHalf() {
        String raw = "vortekDriver=panvk,panvkDriver=FristOneRR,exposedDeviceExtensions=all,"
                + "fristoneWrapper=1"
                + "|vortekDriver=system,fristoneWrapper=0";
        KeyValueSet config = GraphicsDrivers.getVulkanConfig(raw);
        assertEquals("panvk", config.get("vortekDriver"));
        assertEquals("FristOneRR", config.get("panvkDriver"));
        assertEquals("all", config.get("exposedDeviceExtensions"));
        assertTrue(config.getBoolean("fristoneWrapper"));
    }

    @Test public void trailingPipeDoesNotCorruptLastWrapperKey() {
        String raw = "vortekDriver=panvk,panvkDriver=FristOneRR,fristoneWrapper=1|";
        assertTrue(GraphicsDrivers.getVulkanConfig(raw).getBoolean("fristoneWrapper"));
        assertTrue(GraphicsDrivers.getVulkanConfig("vortekDriver=panvk,fristoneWrapper=1").getBoolean("fristoneWrapper"));
        assertTrue(GraphicsDrivers.getVulkanConfig(null).isEmpty());
    }

    @Test public void singleExtensionReturnsOneElementArray() {
        KeyValueSet config = new KeyValueSet("exposedDeviceExtensions=VK_KHR_swapchain");
        assertArrayEquals(
                new String[]{"VK_KHR_swapchain"},
                VortekRendererComponent.Options.parseExposedDeviceExtensions(config));
    }

    @Test public void roundTripThroughGraphicsDriversParseConfigs() {
        String raw = "vkMaxVersion=1.3,"
                + "exposedDeviceExtensions=VK_KHR_swapchain:VK_EXT_debug_utils"
                + "|glMaxVersion=3.2";
        KeyValueSet[] configs = GraphicsDrivers.parseConfigs("vortek,gladio", raw);
        assertArrayEquals(
                new String[]{"VK_KHR_swapchain", "VK_EXT_debug_utils"},
                VortekRendererComponent.Options.parseExposedDeviceExtensions(configs[0]));
        assertEquals("3.2", configs[1].get("glMaxVersion"));
    }

    @Test public void allValueReturnsNull() {
        KeyValueSet config = new KeyValueSet("exposedDeviceExtensions=all");
        assertNull(VortekRendererComponent.Options.parseExposedDeviceExtensions(config));
    }

    @Test public void missingOrEmptyValueReturnsNull() {
        assertNull(VortekRendererComponent.Options.parseExposedDeviceExtensions(
                new KeyValueSet("vkMaxVersion=1.3")));
        assertNull(VortekRendererComponent.Options.parseExposedDeviceExtensions(
                new KeyValueSet("exposedDeviceExtensions=")));
        assertNull(VortekRendererComponent.Options.parseExposedDeviceExtensions(
                new KeyValueSet()));
        assertNull(VortekRendererComponent.Options.parseExposedDeviceExtensions(null));
    }

    @Test public void vkMaxVersionParsesDottedAndLegacyValues() {
        int v13 = (1 << 22) | (3 << 12) | 128;
        int v14 = (1 << 22) | (4 << 12) | 128;
        assertEquals(v13, VortekRendererComponent.Options.parseVkMaxVersion("1.3"));
        assertEquals(v14, VortekRendererComponent.Options.parseVkMaxVersion("1.4"));
        // Old builds stored "1.3"/"1.4" as "13"/"14" via StringUtils.parseNumber.
        assertEquals(v13, VortekRendererComponent.Options.parseVkMaxVersion("13"));
        assertEquals(v14, VortekRendererComponent.Options.parseVkMaxVersion("14"));
    }

    @Test public void malformedVkMaxVersionFallsBackToDefault() {
        int v13 = (1 << 22) | (3 << 12) | 128;
        assertEquals(v13, VortekRendererComponent.Options.parseVkMaxVersion(""));
        assertEquals(v13, VortekRendererComponent.Options.parseVkMaxVersion(null));
        assertEquals(v13, VortekRendererComponent.Options.parseVkMaxVersion("abc"));
        assertEquals(v13, VortekRendererComponent.Options.parseVkMaxVersion("1"));
    }
}
