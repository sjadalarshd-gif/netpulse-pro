package com.netpulse.pro;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.NetworkInfo;
import android.net.TrafficStats;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.telephony.TelephonyManager;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

public class NetworkInspector {
    private final Context context;
    private volatile String cachedPublicIp = "";
    private volatile String cachedIsp = "";
    private volatile String cachedServerCity = "";
    private volatile long lastPublicFetchMs = 0L;

    public NetworkInspector(Context context) {
        this.context = context.getApplicationContext();
    }

    public JSONObject inspect(boolean fetchPublicMeta) {
        JSONObject info = new JSONObject();
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            NetworkInfo active = cm != null ? cm.getActiveNetworkInfo() : null;
            boolean connected = active != null && active.isConnected();
            boolean metered = cm != null && cm.isActiveNetworkMetered();

            String connType = "غير متصل";
            String connCategory = "offline";
            String networkName = "";
            int signalDbm = 0;
            int signalPct = 0;
            int linkSpeedMbps = 0;
            int freqMhz = 0;
            String bandLabel = "";
            String localIp = "";
            String localIpv6 = "";
            String gatewayIp = "";
            String netmask = "";
            String dnsServers = "";
            String ifaceName = "";

            if (connected) {
                int type = active.getType();
                if (type == ConnectivityManager.TYPE_WIFI) {
                    connType = "Wi-Fi";
                    connCategory = "wifi";
                    WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        try {
                            WifiInfo wi = wm.getConnectionInfo();
                            if (wi != null) {
                                String ssid = wi.getSSID();
                                if (ssid != null) {
                                    ssid = ssid.replace("\"", "");
                                    if (!"<unknown ssid>".equalsIgnoreCase(ssid) && !"0x".equals(ssid)) {
                                        networkName = ssid;
                                    }
                                }
                                signalDbm = wi.getRssi();
                                if (signalDbm < -120 || signalDbm > 0) signalDbm = 0;
                                if (signalDbm != 0) {
                                    signalPct = WifiManager.calculateSignalLevel(signalDbm, 101);
                                }
                                linkSpeedMbps = wi.getLinkSpeed();
                                if (Build.VERSION.SDK_INT >= 21) {
                                    freqMhz = wi.getFrequency();
                                    if (freqMhz >= 5925) bandLabel = "6 GHz";
                                    else if (freqMhz >= 4900) bandLabel = "5 GHz";
                                    else if (freqMhz >= 2400) bandLabel = "2.4 GHz";
                                }
                                if (wi.getIpAddress() != 0) {
                                    localIp = intToIpv4(wi.getIpAddress());
                                }
                            }
                        } catch (Exception ignored) {
                        }
                        try {
                            DhcpInfo dhcp = wm.getDhcpInfo();
                            if (dhcp != null) {
                                if (dhcp.gateway != 0) gatewayIp = intToIpv4(dhcp.gateway);
                                if (dhcp.netmask != 0) netmask = intToIpv4(dhcp.netmask);
                                StringBuilder dns = new StringBuilder();
                                if (dhcp.dns1 != 0) dns.append(intToIpv4(dhcp.dns1));
                                if (dhcp.dns2 != 0) {
                                    if (dns.length() > 0) dns.append(", ");
                                    dns.append(intToIpv4(dhcp.dns2));
                                }
                                dnsServers = dns.toString();
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    if (!bandLabel.isEmpty()) {
                        connType = "Wi-Fi (" + bandLabel + ")";
                    }
                } else if (type == ConnectivityManager.TYPE_MOBILE) {
                    connCategory = "mobile";
                    TelephonyManager tm = (TelephonyManager) context.getSystemService(Context.TELEPHONY_SERVICE);
                    String gen = "بيانات الجوال";
                    if (tm != null) {
                        try {
                            String op = tm.getNetworkOperatorName();
                            if (op != null && !op.trim().isEmpty()) networkName = op.trim();
                        } catch (Exception ignored) {
                        }
                        try {
                            int subType = active.getSubtype();
                            gen = mapMobileGen(subType);
                        } catch (Exception ignored) {
                        }
                    }
                    connType = gen;
                } else if (type == ConnectivityManager.TYPE_ETHERNET) {
                    connType = "Ethernet";
                    connCategory = "ethernet";
                } else {
                    connType = active.getTypeName() != null ? active.getTypeName() : "متصل";
                    connCategory = "other";
                }
            }

            // Enumerate NetworkInterfaces for IPv4/IPv6 & interface name
            try {
                Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
                if (ifaces != null) {
                    List<NetworkInterface> list = Collections.list(ifaces);
                    for (int i = 0; i < list.size(); i++) {
                        NetworkInterface nif = list.get(i);
                        if (!nif.isUp() || nif.isLoopback()) continue;
                        String name = nif.getName();
                        Enumeration<InetAddress> addrs = nif.getInetAddresses();
                        while (addrs.hasMoreElements()) {
                            InetAddress addr = addrs.nextElement();
                            if (addr.isLoopbackAddress()) continue;
                            if (addr instanceof Inet4Address) {
                                if (localIp.isEmpty() || name.startsWith("wlan") || name.startsWith("rmnet") || name.startsWith("eth")) {
                                    if (localIp.isEmpty()) localIp = addr.getHostAddress();
                                    if (ifaceName.isEmpty()) ifaceName = name;
                                }
                            } else if (addr instanceof Inet6Address && !addr.isLinkLocalAddress()) {
                                if (localIpv6.isEmpty()) {
                                    String raw = addr.getHostAddress();
                                    int pct = raw.indexOf('%');
                                    localIpv6 = pct > 0 ? raw.substring(0, pct) : raw;
                                }
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }

            if (connected && fetchPublicMeta) {
                long now = System.currentTimeMillis();
                if (cachedPublicIp.isEmpty() || (now - lastPublicFetchMs) > 60000L) {
                    fetchPublicInfo();
                }
            } else if (!connected) {
                cachedPublicIp = "";
                cachedIsp = "";
                cachedServerCity = "";
            }

            long totalRx = TrafficStats.getTotalRxBytes();
            long totalTx = TrafficStats.getTotalTxBytes();
            if (totalRx < 0) totalRx = 0;
            if (totalTx < 0) totalTx = 0;

            info.put("connected", connected);
            info.put("metered", metered);
            info.put("connType", connType);
            info.put("connCategory", connCategory);
            info.put("networkName", networkName);
            info.put("signalDbm", signalDbm);
            info.put("signalPct", signalPct);
            info.put("linkSpeedMbps", linkSpeedMbps);
            info.put("freqMhz", freqMhz);
            info.put("bandLabel", bandLabel);
            info.put("localIp", localIp);
            info.put("localIpv6", localIpv6);
            info.put("gatewayIp", gatewayIp);
            info.put("netmask", netmask);
            info.put("dnsServers", dnsServers);
            info.put("ifaceName", ifaceName);
            info.put("publicIp", cachedPublicIp);
            info.put("ispName", cachedIsp);
            info.put("serverName", cachedServerCity.isEmpty() ? "Cloudflare Edge (Direct)" : cachedServerCity);
            info.put("deviceRxBytes", totalRx);
            info.put("deviceTxBytes", totalTx);
        } catch (Exception ignored) {
        }
        return info;
    }

    public void invalidatePublicCache() {
        lastPublicFetchMs = 0L;
    }

    private void fetchPublicInfo() {
        HttpURLConnection conn = null;
        try {
            URL url = new URL("https://speed.cloudflare.com/meta");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setRequestProperty("User-Agent", "NetPulsePro/1.0");
            if (conn.getResponseCode() == 200) {
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                JSONObject meta = new JSONObject(sb.toString());
                cachedPublicIp = meta.optString("clientIp", "");
                String org = meta.optString("asOrganization", "");
                String country = meta.optString("country", "");
                String city = meta.optString("city", "");
                String colo = meta.optString("colo", "");
                cachedIsp = org.isEmpty() ? country : (country.isEmpty() ? org : org + " (" + country + ")");
                if (!city.isEmpty()) {
                    cachedServerCity = "Cloudflare " + city + (colo.isEmpty() ? "" : " [" + colo + "]");
                } else if (!colo.isEmpty()) {
                    cachedServerCity = "Cloudflare Edge [" + colo + "]";
                }
                lastPublicFetchMs = System.currentTimeMillis();
                return;
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }

        // Lightweight fallback
        try {
            URL url = new URL("https://1.1.1.1/cdn-cgi/trace");
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(3500);
            conn.setReadTimeout(3500);
            if (conn.getResponseCode() == 200) {
                BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                String line;
                while ((line = br.readLine()) != null) {
                    if (line.startsWith("ip=")) cachedPublicIp = line.substring(3).trim();
                    if (line.startsWith("colo=")) cachedServerCity = "Cloudflare [" + line.substring(5).trim() + "]";
                    if (line.startsWith("loc=")) {
                        if (cachedIsp.isEmpty()) cachedIsp = "Region: " + line.substring(4).trim();
                    }
                }
                br.close();
                lastPublicFetchMs = System.currentTimeMillis();
            }
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    public JSONObject pingHost(String host, int probes) {
        JSONObject res = new JSONObject();
        int count = Math.max(1, Math.min(probes, 10));
        int ok = 0;
        double sum = 0, min = Double.MAX_VALUE, max = 0;
        double prev = -1, jitterSum = 0;
        int jitterCount = 0;
        String resolvedIp = "";
        long dnsMs = 0;

        try {
            long tDns0 = System.nanoTime();
            InetAddress addr = InetAddress.getByName(host);
            dnsMs = Math.round((System.nanoTime() - tDns0) / 1000000.0);
            resolvedIp = addr.getHostAddress();

            int[] ports = new int[]{443, 80, 53};
            for (int i = 0; i < count; i++) {
                double rtt = -1;
                // First try TCP connect (accurate and doesn't require ICMP root)
                for (int p = 0; p < ports.length; p++) {
                    Socket sock = new Socket();
                    try {
                        long t0 = System.nanoTime();
                        sock.connect(new InetSocketAddress(addr, ports[p]), 1600);
                        rtt = (System.nanoTime() - t0) / 1000000.0;
                        sock.close();
                        break;
                    } catch (Exception e) {
                        try { sock.close(); } catch (Exception ignored2) {}
                    }
                }
                // Fallback to isReachable (works for local gateway routers)
                if (rtt < 0) {
                    long t0 = System.nanoTime();
                    if (addr.isReachable(1600)) {
                        rtt = (System.nanoTime() - t0) / 1000000.0;
                    }
                }
                if (rtt >= 0) {
                    ok++;
                    sum += rtt;
                    if (rtt < min) min = rtt;
                    if (rtt > max) max = rtt;
                    if (prev >= 0) {
                        jitterSum += Math.abs(rtt - prev);
                        jitterCount++;
                    }
                    prev = rtt;
                }
                try { Thread.sleep(120); } catch (InterruptedException ignored) { break; }
            }
        } catch (Exception e) {
            try { res.put("error", e.getMessage()); } catch (Exception ignored) {}
        }

        try {
            res.put("host", host);
            res.put("ip", resolvedIp);
            res.put("dnsMs", dnsMs);
            res.put("sent", count);
            res.put("received", ok);
            res.put("lossPct", Math.round(((count - ok) * 1000.0) / count) / 10.0);
            res.put("avgMs", ok > 0 ? Math.round((sum / ok) * 10.0) / 10.0 : -1);
            res.put("minMs", ok > 0 && min < Double.MAX_VALUE ? Math.round(min * 10.0) / 10.0 : -1);
            res.put("maxMs", ok > 0 ? Math.round(max * 10.0) / 10.0 : -1);
            res.put("jitterMs", jitterCount > 0 ? Math.round((jitterSum / jitterCount) * 10.0) / 10.0 : 0);
        } catch (Exception ignored) {
        }
        return res;
    }

    private String mapMobileGen(int subType) {
        switch (subType) {
            case 20: // TelephonyManager.NETWORK_TYPE_NR (5G)
                return "5G NR";
            case TelephonyManager.NETWORK_TYPE_LTE:
            case 19: // LTE_CA
                return "4G LTE";
            case TelephonyManager.NETWORK_TYPE_HSPAP:
            case TelephonyManager.NETWORK_TYPE_HSPA:
            case TelephonyManager.NETWORK_TYPE_HSDPA:
            case TelephonyManager.NETWORK_TYPE_HSUPA:
            case TelephonyManager.NETWORK_TYPE_UMTS:
            case TelephonyManager.NETWORK_TYPE_EVDO_0:
            case TelephonyManager.NETWORK_TYPE_EVDO_A:
            case TelephonyManager.NETWORK_TYPE_EVDO_B:
                return "3G HSPA";
            case TelephonyManager.NETWORK_TYPE_EDGE:
            case TelephonyManager.NETWORK_TYPE_GPRS:
            case TelephonyManager.NETWORK_TYPE_CDMA:
                return "2G EDGE";
            default:
                return "بيانات الجوال";
        }
    }

    private String intToIpv4(int ip) {
        return (ip & 0xFF) + "." +
               ((ip >> 8) & 0xFF) + "." +
               ((ip >> 16) & 0xFF) + "." +
               ((ip >> 24) & 0xFF);
    }
}
