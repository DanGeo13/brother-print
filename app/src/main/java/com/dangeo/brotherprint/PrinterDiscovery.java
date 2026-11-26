package com.dangeo.brotherprint;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** Finds IPP printers on the local Wi-Fi using Bonjour / mDNS ("_ipp._tcp"). */
public final class PrinterDiscovery {

    public interface Listener {
        void onPrinterFound(Printer printer);
        void onDiscoveryError(String message);
    }

    private static final String SERVICE_TYPE = "_ipp._tcp.";

    private final NsdManager nsd;
    private final WifiManager wifi;
    private final Listener listener;
    private final ArrayDeque<NsdServiceInfo> toResolve = new ArrayDeque<>();
    private final Set<String> seen = new HashSet<>();
    private NsdManager.DiscoveryListener discoveryListener;
    private WifiManager.MulticastLock lock;
    private boolean resolving;

    public PrinterDiscovery(Context ctx, Listener listener) {
        Context app = ctx.getApplicationContext();
        this.nsd = (NsdManager) app.getSystemService(Context.NSD_SERVICE);
        this.wifi = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
        this.listener = listener;
    }

    public synchronized void start() {
        stop();
        seen.clear();
        toResolve.clear();
        resolving = false;
        try {
            lock = wifi.createMulticastLock("BrotherPrint-mdns");
            lock.setReferenceCounted(false);
            lock.acquire();
        } catch (Exception ignored) {
        }

        discoveryListener = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String type, int errorCode) {
                listener.onDiscoveryError("Search failed to start (code " + errorCode + ")");
            }
            @Override public void onStopDiscoveryFailed(String type, int errorCode) {}
            @Override public void onDiscoveryStarted(String type) {}
            @Override public void onDiscoveryStopped(String type) {}
            @Override public void onServiceFound(NsdServiceInfo info) { enqueue(info); }
            @Override public void onServiceLost(NsdServiceInfo info) {}
        };
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
        } catch (Exception e) {
            listener.onDiscoveryError("Search failed: " + e.getMessage());
        }
    }

    public synchronized void stop() {
        if (discoveryListener != null) {
            try {
                nsd.stopServiceDiscovery(discoveryListener);
            } catch (Exception ignored) {
            }
            discoveryListener = null;
        }
        if (lock != null) {
            try {
                lock.release();
            } catch (Exception ignored) {
            }
            lock = null;
        }
    }

    private synchronized void enqueue(NsdServiceInfo info) {
        toResolve.add(info);
        resolveNext();
    }

    // NsdManager can only resolve one service at a time, so resolve them in a queue.
    @SuppressWarnings("deprecation")
    private synchronized void resolveNext() {
        if (resolving || toResolve.isEmpty()) return;
        resolving = true;
        NsdServiceInfo next = toResolve.poll();
        try {
            nsd.resolveService(next, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                    done();
                }

                @Override public void onServiceResolved(NsdServiceInfo info) {
                    try {
                        handleResolved(info);
                    } finally {
                        done();
                    }
                }
            });
        } catch (Exception e) {
            resolving = false;
        }
    }

    private synchronized void done() {
        resolving = false;
        resolveNext();
    }

    @SuppressWarnings("deprecation")
    private void handleResolved(NsdServiceInfo info) {
        InetAddress addr = info.getHost();
        if (addr == null) return;
        String host = addr.getHostAddress();
        boolean ipv4 = addr instanceof Inet4Address;
        Map<String, byte[]> txt = info.getAttributes();
        String rp = txtValue(txt, "rp");
        String ty = txtValue(txt, "ty");
        String name = ty != null ? ty : info.getServiceName();
        Printer p = new Printer(name, host, info.getPort(), rp);
        synchronized (this) {
            // The same printer can show up twice (IPv4 + IPv6). Prefer IPv4.
            String k = p.name + "|" + p.port;
            if (ipv4) {
                if (!seen.add(k + "|v4")) return;
            } else {
                if (seen.contains(k + "|v4") || !seen.add(k + "|v6")) return;
            }
        }
        listener.onPrinterFound(p);
    }

    private static String txtValue(Map<String, byte[]> txt, String key) {
        if (txt == null) return null;
        byte[] v = txt.get(key);
        if (v == null) return null;
        return new String(v, StandardCharsets.UTF_8);
    }
}
