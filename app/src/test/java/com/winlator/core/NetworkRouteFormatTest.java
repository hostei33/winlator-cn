package com.winlator.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

// Goal: verify generated route lines follow Linux /proc/net/route hex byte order so
// Wine's nsiproxy parses destination/gateway/mask into the right addresses.
public class NetworkRouteFormatTest {
    @Test public void defaultRouteWithGateway() {
        byte[] gateway = {10, 94, 66, (byte) 90};
        assertEquals("rmnet_data3 00000000 5A425E0A 0003 0 0 0 00000000 0 0 0",
                NetworkHelper.formatIPv4RouteLine("rmnet_data3", new byte[]{0, 0, 0, 0}, 0, gateway));
    }

    @Test public void connectedSubnetRouteWithoutGateway() {
        byte[] destination = {10, 94, 66, (byte) 88};
        assertEquals("rmnet_data3 58425E0A 00000000 0001 0 0 0 FCFFFFFF 0 0 0",
                NetworkHelper.formatIPv4RouteLine("rmnet_data3", destination, 30, null));
    }

    @Test public void hostAndWifiRoutes() {
        assertEquals("wlan0 0001A8C0 00000000 0001 0 0 0 00FFFFFF 0 0 0",
                NetworkHelper.formatIPv4RouteLine("wlan0", new byte[]{(byte) 192, (byte) 168, 1, 0}, 24, null));
        assertEquals("wlan0 0A01A8C0 00000000 0001 0 0 0 FFFFFFFF 0 0 0",
                NetworkHelper.formatIPv4RouteLine("wlan0", new byte[]{(byte) 192, (byte) 168, 1, 10}, 32, new byte[]{0, 0, 0, 0}));
    }
}
