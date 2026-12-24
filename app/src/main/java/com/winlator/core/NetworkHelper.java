package com.winlator.core;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.IpPrefix;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.RouteInfo;
import android.system.OsConstants;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class NetworkHelper {
    private final ConnectivityManager connectivityManager;

    public static class IFAddress {
        public String name = "eth0";
        public int flags = 0;
        public int family = OsConstants.AF_INET;
        public int scopeId = 0;
        public String address = "0";
        public String netmask = "0";

        @NonNull
        @Override
        public String toString() {
            return name+","+flags+","+family+","+scopeId+","+address+","+netmask;
        }
    }

    public NetworkHelper(Context context) {
        connectivityManager = (ConnectivityManager)context.getSystemService(Context.CONNECTIVITY_SERVICE);
    }

    /**
     * 选择给容器用的网络。
     *
     * 优先使用当前活动的 Wi-Fi / 有线网络；如果活动网络是 VPN（tun）或蜂窝，而手机同时
     * 连着 Wi-Fi，则改用 Wi-Fi/有线，否则 eth0 会拿到 VPN 或蜂窝网段的地址，局域网广播
     * 根本发不到同网段的其它设备。只有确实没有 Wi-Fi/有线网络时才回退到活动网络。
     */
    @Nullable
    private Network selectNetwork() {
        if (connectivityManager == null) return null;

        Network active = null;
        Network fallbackWifi = null;

        try {
            active = connectivityManager.getActiveNetwork();
            if (isWifiOrEthernet(active)) return active;

            Network[] networks = connectivityManager.getAllNetworks();
            if (networks != null) {
                for (Network network : networks) {
                    NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(network);
                    if (capabilities == null) continue;
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue;
                    boolean ethernet = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET);
                    boolean wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
                    if (!ethernet && !wifi) continue;
                    if (!hasIPv4Address(connectivityManager.getLinkProperties(network))) continue;
                    if (ethernet) return network;
                    if (fallbackWifi == null) fallbackWifi = network;
                }
            }
        }
        catch (RuntimeException ignored) {
        }

        return fallbackWifi != null ? fallbackWifi : active;
    }

    private boolean isWifiOrEthernet(@Nullable Network network) {
        if (network == null) return false;
        NetworkCapabilities capabilities = connectivityManager.getNetworkCapabilities(network);
        if (capabilities == null) return false;
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false;
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return false;
        return hasIPv4Address(connectivityManager.getLinkProperties(network));
    }

    private static boolean hasIPv4Address(@Nullable LinkProperties linkProperties) {
        if (linkProperties == null) return false;
        for (LinkAddress linkAddress : linkProperties.getLinkAddresses()) {
            if (linkAddress.getAddress() instanceof Inet4Address) return true;
        }
        return false;
    }

    @Nullable
    public String getIPv4Address() {
        if (connectivityManager == null) return null;
        Network network = selectNetwork();
        if (network == null) return null;
        LinkProperties linkProperties = connectivityManager.getLinkProperties(network);
        if (linkProperties == null) return null;

        for (LinkAddress linkAddress : linkProperties.getLinkAddresses()) {
            InetAddress address = linkAddress.getAddress();
            if (address instanceof Inet4Address) return address.getHostAddress();
        }
        return null;
    }

    public List<String> getDnsServers() {
        ArrayList<String> result = new ArrayList<>();
        if (connectivityManager == null) return result;
        Network network = selectNetwork();
        if (network == null) return result;
        LinkProperties linkProperties = connectivityManager.getLinkProperties(network);
        if (linkProperties == null) return result;

        for (InetAddress dns : linkProperties.getDnsServers()) {
            // link-local/multicast DNS 去掉 scope 后无法路由，不写入 resolv.conf。
            if (dns.isAnyLocalAddress() || dns.isLinkLocalAddress() || dns.isMulticastAddress()) continue;
            String host = stripScopeId(dns.getHostAddress());
            if (!host.isEmpty() && !result.contains(host)) result.add(host);
        }
        return result;
    }

    public List<IFAddress> getIFAddresses() {
        ArrayList<IFAddress> result = new ArrayList<>();
        if (connectivityManager == null) return result;

        Network network = selectNetwork();
        if (network == null) return result;
        LinkProperties linkProperties = connectivityManager.getLinkProperties(network);
        if (linkProperties == null) return result;

        // 优先写真实的网卡名（wlan0 / rmnet_data0 等）而不是固定 eth0：
        // Wine 的 nsiproxy 会拿这个名字去 ioctl SIOCGIFFLAGS 取运行状态，并和
        // /proc/net/route 里的接口名比对来生成路由表。固定 eth0 在容器里并不存在，
        // 会导致适配器显示 DOWN/unknown、路由表为空；取不到真实名字时再回退 eth0。
        String interfaceName = linkProperties.getInterfaceName();
        if (interfaceName == null || interfaceName.isEmpty()) interfaceName = "eth0";

        for (LinkAddress linkAddress : linkProperties.getLinkAddresses()) {
            InetAddress address = linkAddress.getAddress();
            boolean ipv6 = address instanceof Inet6Address;
            if (!(address instanceof Inet4Address || ipv6)) continue;

            IFAddress ifAddress = new IFAddress();
            ifAddress.name = interfaceName;
            if (ipv6) {
                ifAddress.family = OsConstants.AF_INET6;
                ifAddress.scopeId = ((Inet6Address)address).getScopeId();
            }

            ifAddress.address = stripScopeId(address.getHostAddress());
            ifAddress.netmask = formatNetmask(linkAddress.getPrefixLength(), ipv6);
            ifAddress.flags = OsConstants.IFF_UP | OsConstants.IFF_RUNNING;

            result.add(ifAddress);
        }
        return result;
    }

    /**
     * 生成 Wine nsiproxy 可读的 IPv4 路由行（/proc/net/route 格式）。
     * 容器内读不到 /proc/net/route，补丁后的 nsiproxy 会改读 tmp/route。
     */
    public List<String> getIPv4RouteLines() {
        ArrayList<String> result = new ArrayList<>();
        if (connectivityManager == null) return result;
        Network network = selectNetwork();
        if (network == null) return result;
        LinkProperties linkProperties = connectivityManager.getLinkProperties(network);
        if (linkProperties == null) return result;

        String adapterName = linkProperties.getInterfaceName();
        if (adapterName == null || adapterName.isEmpty()) adapterName = "eth0";

        for (RouteInfo route : linkProperties.getRoutes()) {
            try {
                if (route.getType() != RouteInfo.RTN_UNICAST) continue;
                IpPrefix destination = route.getDestination();
                if (destination == null) continue;
                InetAddress destAddress = destination.getAddress();
                if (!(destAddress instanceof Inet4Address)) continue;

                String routeInterface = route.getInterface();
                if (routeInterface != null && !routeInterface.isEmpty() && !routeInterface.equals(adapterName)) continue;

                InetAddress gateway = route.getGateway();
                byte[] gatewayBytes = (gateway instanceof Inet4Address && !gateway.isAnyLocalAddress()) ? gateway.getAddress() : null;
                result.add(formatIPv4RouteLine(adapterName, destAddress.getAddress(),
                        destination.getPrefixLength(), gatewayBytes));
            }
            catch (RuntimeException ignored) {
            }
        }
        return result;
    }

    /**
     * 按 /proc/net/route 的十六进制字节序生成一行：
     * Iface Destination Gateway Flags RefCnt Use Metric Mask MTU Window IRTT。
     * 内核把网络序 __be32 按本机小端值打印，所以这里需要把小端读数再格式化为 16 进制。
     */
    public static String formatIPv4RouteLine(String interfaceName, byte[] destination, int prefixLength, @Nullable byte[] gateway) {
        if (interfaceName == null || interfaceName.isEmpty()) interfaceName = "eth0";
        int prefix = Math.max(0, Math.min(32, prefixLength));
        long destinationValue = littleEndian32(destination);
        boolean hasGateway = gateway != null && gateway.length == 4 && littleEndian32(gateway) != 0;
        long gatewayValue = hasGateway ? littleEndian32(gateway) : 0;
        long maskValue = prefix == 0 ? 0 : ((0xFFFFFFFFL << (32 - prefix)) & 0xFFFFFFFFL);
        long maskLittleEndian = reverseBytes32(maskValue);
        int flags = 0x1 | (hasGateway ? 0x2 : 0);
        return String.format(Locale.US, "%s %08X %08X %04X 0 0 0 %08X 0 0 0",
                interfaceName, destinationValue, gatewayValue, flags, maskLittleEndian);
    }

    private static long littleEndian32(byte[] bytes) {
        return (bytes[0] & 0xFFL) | ((bytes[1] & 0xFFL) << 8) |
                ((bytes[2] & 0xFFL) << 16) | ((bytes[3] & 0xFFL) << 24);
    }

    private static long reverseBytes32(long value) {
        return ((value & 0xFFL) << 24) | ((value & 0xFF00L) << 8) |
                ((value & 0xFF0000L) >> 8) | ((value >> 24) & 0xFFL);
    }

    private static String stripScopeId(String hostAddress) {
        int index = hostAddress.indexOf('%');
        return index >= 0 ? hostAddress.substring(0, index) : hostAddress;
    }

    public static String formatIpAddress(int ipAddress) {
        return (ipAddress & 255)+"."+((ipAddress >> 8) & 255)+"."+((ipAddress >> 16) & 255)+"."+((ipAddress >> 24) & 255);
    }

    public static String formatNetmask(int prefixLength) {
        return formatNetmask(prefixLength, false);
    }

    /**
     * 把任意前缀长度转换为点分十进制（IPv4）或八组十六进制（IPv6）掩码。
     * 旧实现只认 /8 /16 /24 /32 /64，路由器用 /22、/23 或 IPv6 非 /64 时会写出空串，
     * Windows 侧据此计算子网广播地址就会出错。
     */
    public static String formatNetmask(int prefixLength, boolean ipv6) {
        if (ipv6) {
            prefixLength = Math.max(0, Math.min(128, prefixLength));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                int bits = Math.max(0, Math.min(16, prefixLength - i * 16));
                int value = bits == 0 ? 0 : (0xFFFF << (16 - bits)) & 0xFFFF;
                if (i > 0) sb.append(':');
                sb.append(Integer.toHexString(value));
            }
            return sb.toString();
        }

        prefixLength = Math.max(0, Math.min(32, prefixLength));
        long mask = prefixLength == 0 ? 0L : (0xFFFFFFFFL << (32 - prefixLength)) & 0xFFFFFFFFL;
        return ((mask >> 24) & 255)+"."+((mask >> 16) & 255)+"."+((mask >> 8) & 255)+"."+(mask & 255);
    }

    public boolean isConnected() {
        NetworkInfo networkInfo = connectivityManager != null ? connectivityManager.getActiveNetworkInfo() : null;
        if (networkInfo == null) return false;
        int type = networkInfo.getType();
        return networkInfo.isAvailable() && networkInfo.isConnectedOrConnecting() && (type == ConnectivityManager.TYPE_WIFI || type == ConnectivityManager.TYPE_ETHERNET  || type == ConnectivityManager.TYPE_MOBILE);
    }
}
