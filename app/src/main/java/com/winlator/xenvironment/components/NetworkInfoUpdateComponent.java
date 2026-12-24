package com.winlator.xenvironment.components;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.wifi.WifiManager;

import com.winlator.core.FileUtils;
import com.winlator.core.NetworkHelper;
import com.winlator.xenvironment.EnvironmentComponent;

import java.io.File;
import java.util.List;

public class NetworkInfoUpdateComponent extends EnvironmentComponent {
    private BroadcastReceiver broadcastReceiver;
    private WifiManager.MulticastLock multicastLock;

    @Override
    public void start() {
        Context context = environment.getContext();
        final NetworkHelper networkHelper = new NetworkHelper(context);
        updateIFAddrsFile(networkHelper.getIFAddresses());
        updateEtcHostsFile(networkHelper.getIPv4Address());
        updateResolvConfFile(networkHelper.getDnsServers());
        updateRouteFile(networkHelper.getIPv4RouteLines());

        broadcastReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                updateIFAddrsFile(networkHelper.getIFAddresses());
                updateEtcHostsFile(networkHelper.getIPv4Address());
                updateResolvConfFile(networkHelper.getDnsServers());
                updateRouteFile(networkHelper.getIPv4RouteLines());
            }
        };

        IntentFilter filter = new IntentFilter();
        filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        context.registerReceiver(broadcastReceiver, filter);
        // Acquire only after setup succeeds so a start() failure cannot leak
        // the multicast lock.
        acquireMulticastLock(context);
    }

    @Override
    public void stop() {
        if (broadcastReceiver != null) {
            try {
                environment.getContext().unregisterReceiver(broadcastReceiver);
            }
            catch (RuntimeException ignored) {
            }
            broadcastReceiver = null;
        }
        releaseMulticastLock();
    }

    /**
     * 容器运行期间持有 Wi-Fi 组播锁，减少部分机型在 Wi-Fi 省电模式下丢弃局域网广播/组播包。
     */
    private void acquireMulticastLock(Context context) {
        try {
            WifiManager wifiManager = (WifiManager)context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifiManager == null) return;
            if (multicastLock == null) {
                multicastLock = wifiManager.createMulticastLock("winlator-lan");
                multicastLock.setReferenceCounted(false);
            }
            if (!multicastLock.isHeld()) multicastLock.acquire();
        }
        catch (RuntimeException ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        }
        catch (RuntimeException ignored) {
        }
        multicastLock = null;
    }

    private void updateIFAddrsFile(List<NetworkHelper.IFAddress> ifAddresses) {
        File file = new File(environment.getRootFS().getTmpDir(), "ifaddrs");
        FileUtils.writeString(file, formatIFAddrsContent(ifAddresses));
    }

    /**
     * Wine 的 nsiproxy 用 strtok(line, ",") 逐字段解析 ifaddrs，只认逗号分隔，
     * 不会去掉行尾的 '\n'。若 netmask 是行尾最后一个字段，非最后一行会带上 '\n'，
     * inet_pton() 解析失败使掩码变成 0.0.0.0（蜂窝网络下 IPv4 常在前、IPv6 在后，
     * 表现为掩码缺失、无法算子网广播地址）。多写一个逗号占位字段，让 '\n' 落到
     * 被 nsiproxy 忽略的第 7 个字段上，netmask 就能被完整解析。
     */
    static String formatIFAddrsContent(List<NetworkHelper.IFAddress> ifAddresses) {
        StringBuilder content = new StringBuilder();
        if (!ifAddresses.isEmpty()) {
            for (NetworkHelper.IFAddress ifAddress : ifAddresses) {
                if (content.length() > 0) content.append('\n');
                content.append(ifAddress.toString()).append(",0");
            }
        }
        else content.append((new NetworkHelper.IFAddress()).toString()).append(",0");
        return content.toString();
    }

    private void updateEtcHostsFile(String ipAddress) {
        String ip = ipAddress != null ? ipAddress : "127.0.0.1";
        File file = new File(environment.getRootFS().getRootDir(), "etc/hosts");
        FileUtils.writeString(file, ip+"\tlocalhost\n");
    }

    private void updateResolvConfFile(List<String> dnsServers) {
        if (dnsServers.isEmpty()) return;
        StringBuilder content = new StringBuilder();
        for (String dns : dnsServers) {
            content.append("nameserver ").append(dns).append('\n');
        }
        File file = new File(environment.getRootFS().getRootDir(), "etc/resolv.conf");
        FileUtils.writeString(file, content.toString());
    }

    private void updateRouteFile(List<String> routeLines) {
        File file = new File(environment.getRootFS().getTmpDir(), "route");
        StringBuilder content = new StringBuilder("Iface\tDestination\tGateway\tFlags\tRefCnt\tUse\tMetric\tMask\tMTU\tWindow\tIRTT\n");
        for (String line : routeLines) {
            content.append(line).append('\n');
        }
        FileUtils.writeString(file, content.toString());
    }
}
