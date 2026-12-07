package ru.myvpn.client;

import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.Looper;
import android.system.OsConstants;

import io.nekohasekai.libbox.BridgeOptions;
import io.nekohasekai.libbox.BridgeSession;
import io.nekohasekai.libbox.CommandServerHandler;
import io.nekohasekai.libbox.ConnectionOwner;
import io.nekohasekai.libbox.ExchangeContext;
import io.nekohasekai.libbox.InterfaceUpdateListener;
import io.nekohasekai.libbox.Libbox;
import io.nekohasekai.libbox.LocalDNSTransport;
import io.nekohasekai.libbox.NeighborUpdateListener;
import io.nekohasekai.libbox.NetworkInterface;
import io.nekohasekai.libbox.NetworkInterfaceIterator;
import io.nekohasekai.libbox.Notification;
import io.nekohasekai.libbox.PlatformInterface;
import io.nekohasekai.libbox.PlatformUser;
import io.nekohasekai.libbox.ShellSession;
import io.nekohasekai.libbox.StringIterator;
import io.nekohasekai.libbox.SystemProxyStatus;
import io.nekohasekai.libbox.TunOptions;
import io.nekohasekai.libbox.WIFIState;

import java.net.Inet4Address;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

final class TunnelPlatform implements PlatformInterface, CommandServerHandler {
    private final TunnelService service;
    private final ConnectivityManager connectivity;
    private ConnectivityManager.NetworkCallback monitor;
    private volatile Network physicalNetwork;

    TunnelPlatform(TunnelService service) {
        this.service = service;
        connectivity = service.getSystemService(ConnectivityManager.class);
    }

    @Override public int openTun(TunOptions options) throws Exception { return service.establishTunnel(options); }
    @Override public boolean usePlatformAutoDetectInterfaceControl() { return true; }
    @Override public void autoDetectInterfaceControl(int fd) throws Exception {
        if (!service.protect(fd)) throw new SocketException("Could not protect the outbound socket");
    }

    @Override public void startDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        Network current = connectivity.getActiveNetwork();
        physicalNetwork = current != null && isPhysical(connectivity.getNetworkCapabilities(current)) ? current : null;
        updateDefault(listener, physicalNetwork == null ? null : connectivity.getLinkProperties(physicalNetwork));
        monitor = new ConnectivityManager.NetworkCallback() {
            @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                physicalNetwork = isPhysical(capabilities) ? network : null;
                if (physicalNetwork == null) updateDefault(listener, null);
            }
            @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) {
                if (network.equals(physicalNetwork)) updateDefault(listener, properties);
            }
            @Override public void onLost(Network network) {
                if (network.equals(physicalNetwork)) {
                    physicalNetwork = null;
                    updateDefault(listener, null);
                }
            }
        };
        connectivity.registerBestMatchingNetworkCallback(new NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build(), monitor,
            new Handler(Looper.getMainLooper()));
    }

    Network physicalNetwork() { return physicalNetwork; }

    private static boolean isPhysical(NetworkCapabilities capabilities) {
        return capabilities != null && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN);
    }

    private void updateDefault(InterfaceUpdateListener listener, LinkProperties properties) {
        if (properties != null && properties.getInterfaceName() != null) {
            try {
                var device = java.net.NetworkInterface.getByName(properties.getInterfaceName());
                if (device != null) {
                    listener.updateDefaultInterface(device.getName(), device.getIndex(), false, false);
                    return;
                }
            } catch (SocketException ignored) { }
        }
        listener.updateDefaultInterface("", -1, false, false);
    }

    @Override public void closeDefaultInterfaceMonitor(InterfaceUpdateListener listener) {
        if (monitor == null) return;
        connectivity.unregisterNetworkCallback(monitor);
        monitor = null;
    }

    @Override public NetworkInterfaceIterator getInterfaces() throws Exception {
        List<NetworkInterface> result = new ArrayList<>();
        for (Network network : connectivity.getAllNetworks()) {
            LinkProperties properties = connectivity.getLinkProperties(network);
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(network);
            if (properties == null || properties.getInterfaceName() == null || !isPhysical(caps)) continue;
            var device = java.net.NetworkInterface.getByName(properties.getInterfaceName());
            if (device == null) continue;
            var item = new NetworkInterface();
            item.setName(device.getName());
            item.setIndex(device.getIndex());
            item.setMTU(device.getMTU());
            item.setFlags(device.isUp() ? OsConstants.IFF_UP | OsConstants.IFF_RUNNING : 0);
            item.setMetered(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED));
            item.setType(caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ? Libbox.InterfaceTypeWIFI
                : caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ? Libbox.InterfaceTypeCellular
                : caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ? Libbox.InterfaceTypeEthernet
                : Libbox.InterfaceTypeOther);
            ArrayList<String> addresses = new ArrayList<>();
            for (var address : properties.getLinkAddresses()) addresses.add(address.toString());
            item.setAddresses(strings(addresses));
            ArrayList<String> dns = new ArrayList<>();
            for (var address : properties.getDnsServers()) dns.add(address.getHostAddress());
            item.setDNSServer(strings(dns));
            result.add(item);
        }
        Iterator<NetworkInterface> iterator = result.iterator();
        return new NetworkInterfaceIterator() {
            @Override public boolean hasNext() { return iterator.hasNext(); }
            @Override public NetworkInterface next() { return iterator.next(); }
        };
    }

    private StringIterator strings(List<String> list) {
        Iterator<String> iterator = list.iterator();
        return new StringIterator() {
            @Override public boolean hasNext() { return iterator.hasNext(); }
            @Override public int len() { return list.size(); }
            @Override public String next() { return iterator.next(); }
        };
    }

    @Override public void serviceStop() { service.disconnect(); }
    @Override public void serviceReload() { throw new UnsupportedOperationException(); }
    @Override public SystemProxyStatus getSystemProxyStatus() { return new SystemProxyStatus(); }
    @Override public void setSystemProxyEnabled(boolean enabled) { throw new UnsupportedOperationException(); }
    @Override public void writeDebugMessage(String message) { }
    @Override public void triggerNativeCrash() { throw new UnsupportedOperationException(); }
    @Override public int connectSSHAgent() { throw new UnsupportedOperationException(); }
    @Override public LocalDNSTransport localDNSTransport() {
        return new LocalDNSTransport() {
            @Override public boolean raw() { return false; }

            @Override public void lookup(ExchangeContext context, String family, String host) {
                Network network = physicalNetwork;
                if (network == null) {
                    context.errorCode(2);
                    return;
                }
                List<String> addresses = new ArrayList<>();
                try {
                    boolean ipv4 = "ip4".equals(family);
                    for (var address : network.getAllByName(host)) {
                        if ((address instanceof Inet4Address) == ipv4) addresses.add(address.getHostAddress());
                    }
                    context.success(String.join("\n", addresses));
                } catch (UnknownHostException error) {
                    context.errorCode(3);
                }
            }

            @Override public void exchange(ExchangeContext context, byte[] message) {
                throw new UnsupportedOperationException("Only address lookups are supported");
            }
        };
    }
    @Override public ConnectionOwner findConnectionOwner(int protocol, String source, int sourcePort,
                                                          String destination, int destinationPort) {
        throw new UnsupportedOperationException();
    }
    @Override public boolean underNetworkExtension() { return false; }
    @Override public boolean includeAllNetworks() { return false; }
    @Override public WIFIState readWIFIState() { return null; }
    @Override public void clearDNSCache() { }
    @Override public void sendNotification(Notification notification) { }
    @Override public void cancelNotification(String identifier, int type) { }
    @Override public void startNeighborMonitor(NeighborUpdateListener listener) { }
    @Override public void closeNeighborMonitor(NeighborUpdateListener listener) { }
    @Override public void registerMyInterface(String name) { }
    @Override public boolean usePlatformShell() { return false; }
    @Override public void checkPlatformShell() { throw new UnsupportedOperationException(); }
    @Override public ShellSession openShellSession(PlatformUser user, String command, StringIterator environment,
                                                   String terminal, int rows, int columns) {
        throw new UnsupportedOperationException();
    }
    @Override public PlatformUser lookupUser(String username) { throw new UnsupportedOperationException(); }
    @Override public String lookupSFTPServer() { throw new UnsupportedOperationException(); }
    @Override public String readSystemSSHHostKey() { throw new UnsupportedOperationException(); }
    @Override public String tailscaleHostname() { return ""; }
    @Override public boolean usePlatformBridge() { return false; }
    @Override public BridgeSession createBridge(BridgeOptions options) { throw new UnsupportedOperationException(); }
}

