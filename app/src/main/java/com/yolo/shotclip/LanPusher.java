package com.yolo.shotclip;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.List;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * ShotClip v5 LAN / Tailscale direct pusher.
 *
 * Strictly event-driven (called only from ShotClip-Worker on confirmed screenshot events):
 * - Zero timers, zero polling, zero periodic scans, zero persistent connections,
 *   zero heartbeats, zero WakeLock, zero NsdManager, zero new Android permissions.
 * - Uses raw java.net.Socket HTTP/1.1 POST (Connection: close) with 64 KiB streaming
 *   to bypass Android 9+ cleartextTrafficPermitted restrictions and avoid third-party deps.
 * - Passive cooldown (30s) resets immediately when local network/subnet changes.
 * - One-shot on-demand UDP broadcast discovery (150ms) runs only on same-WiFi connect timeout.
 */
final class LanPusher {

    static final String CONFIG_FILE_NAME = "shotclip_lan.conf";
    static final int DEFAULT_PORT = 18932;
    static final int DISCOVER_PORT = 18933;

    static final int LAN_CONNECT_TIMEOUT_MS = 250;
    static final int LAN_IO_TIMEOUT_MS = 700;
    static final int ON_DEMAND_DISCOVER_TIMEOUT_MS = 150;
    static final int TAILSCALE_CONNECT_TIMEOUT_MS = 350;
    static final int TAILSCALE_IO_TIMEOUT_MS = 1200;
    static final long LAN_COOLDOWN_MS = 30_000L;
    static final int STREAM_BUF_BYTES = 64 * 1024;
    static final String PROTOCOL_VERSION = "1";

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    // Config loaded once at process start; owned by ShotClip-Worker thread.
    private boolean mConfigLoaded = false;
    private boolean mEnabled = false;
    private String mLanIp = "";
    private String mLanSubnet = "";
    private String mTailscaleIp = "";
    private int mPort = DEFAULT_PORT;
    private String mToken = "";
    // Fixed default false per user decision: avoid 5s WeType cloud ghost-overwrite on G15.
    private boolean mAlwaysSetPhoneClipboard = false;
    private boolean mConfigDirty = false;

    // Zero-timer passive cooldown state (ShotClip-Worker thread only).
    private long mLanFailUntilElapsedMs = 0L;
    private String mLastLocalSubnet = "";

    static final class PushResult {
        final boolean ok;
        final long elapsedMs;
        final String reason;

        PushResult(boolean ok, long elapsedMs, String reason) {
            this.ok = ok;
            this.elapsedMs = elapsedMs;
            this.reason = reason;
        }

        static PushResult success(long elapsedMs, String reason) {
            return new PushResult(true, elapsedMs, reason);
        }

        static PushResult fail(long elapsedMs, String reason) {
            return new PushResult(false, elapsedMs, reason);
        }
    }

    private static final class NetInfo {
        final boolean hasWifi;
        final boolean hasVpn;
        final boolean hasCellular;
        final String localIpv4;
        final String localSubnet24;
        final String broadcastIpv4;

        NetInfo(boolean hasWifi, boolean hasVpn, boolean hasCellular,
                String localIpv4, String localSubnet24, String broadcastIpv4) {
            this.hasWifi = hasWifi;
            this.hasVpn = hasVpn;
            this.hasCellular = hasCellular;
            this.localIpv4 = localIpv4;
            this.localSubnet24 = localSubnet24;
            this.broadcastIpv4 = broadcastIpv4;
        }
    }

    private static final class HttpOutcome {
        final boolean ok;
        final boolean connectTimedOut;
        final String reason;

        HttpOutcome(boolean ok, boolean connectTimedOut, String reason) {
            this.ok = ok;
            this.connectTimedOut = connectTimedOut;
            this.reason = reason;
        }
    }

    private static final class DiscoveredEndpoint {
        final String ip;
        final int port;

        DiscoveredEndpoint(String ip, int port) {
            this.ip = ip;
            this.port = port;
        }
    }

    /** Load shotclip_lan.conf once at startup (zero disk I/O on screenshot hot path). */
    void loadConfigOnce(Context ctx) {
        if (mConfigLoaded) {
            return;
        }
        mConfigLoaded = true;
        File f = new File(ctx.getFilesDir(), CONFIG_FILE_NAME);
        if (!f.exists() || !f.isFile()) {
            return;
        }
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                int eq = line.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String k = line.substring(0, eq).trim().toLowerCase(Locale.US);
                String v = line.substring(eq + 1).trim();
                if ("enabled".equals(k)) {
                    mEnabled = "true".equalsIgnoreCase(v) || "1".equals(v);
                } else if ("lan_ip".equals(k)) {
                    mLanIp = v;
                } else if ("lan_subnet".equals(k)) {
                    mLanSubnet = normalizeSubnet24(v);
                } else if ("tailscale_ip".equals(k)) {
                    mTailscaleIp = v;
                } else if ("port".equals(k)) {
                    mPort = parsePort(v, DEFAULT_PORT);
                } else if ("token".equals(k)) {
                    mToken = v;
                } else if ("always_set_phone_clipboard".equals(k)) {
                    mAlwaysSetPhoneClipboard = "true".equalsIgnoreCase(v) || "1".equals(v);
                }
            }
            if (mLanSubnet.isEmpty() && !mLanIp.isEmpty()) {
                mLanSubnet = subnet24Of(mLanIp);
            }
            MainHook.log("LAN config loaded enabled=" + mEnabled
                    + " hasLan=" + (!mLanIp.isEmpty())
                    + " hasTs=" + (!mTailscaleIp.isEmpty())
                    + " port=" + mPort
                    + " alwaysClip=" + mAlwaysSetPhoneClipboard);
        } catch (Throwable t) {
            MainHook.log("LAN config load failed: " + t.getClass().getSimpleName());
            mEnabled = false;
        } finally {
            closeQuietly(br);
        }
    }

    boolean isEnabled() {
        return mEnabled
                && !mToken.isEmpty()
                && (!mLanIp.isEmpty() || !mTailscaleIp.isEmpty());
    }

    boolean alwaysSetPhoneClipboard() {
        return mAlwaysSetPhoneClipboard;
    }

    /** Called asynchronously from MainHook.persistStateToDisk() off the hot path. */
    void persistConfigIfDirty(Context ctx) {
        if (!mConfigDirty) {
            return;
        }
        FileOutputStream out = null;
        try {
            StringBuilder sb = new StringBuilder(256);
            sb.append("enabled=").append(mEnabled).append('\n');
            sb.append("lan_ip=").append(mLanIp).append('\n');
            sb.append("lan_subnet=").append(mLanSubnet).append('\n');
            sb.append("tailscale_ip=").append(mTailscaleIp).append('\n');
            sb.append("port=").append(mPort).append('\n');
            sb.append("token=").append(mToken).append('\n');
            sb.append("always_set_phone_clipboard=").append(mAlwaysSetPhoneClipboard).append('\n');
            File f = new File(ctx.getFilesDir(), CONFIG_FILE_NAME);
            out = new FileOutputStream(f);
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            mConfigDirty = false;
        } catch (Throwable ignored) {
        } finally {
            closeQuietly(out);
        }
    }

    /**
     * Attempt to push screenshot directly to G15 over physical LAN or Tailscale VPN.
     * Runs synchronously on ShotClip-Worker with strict short timeouts.
     */
    PushResult tryPush(
            Context ctx,
            Uri contentUri,
            String shotId,
            String displayName,
            long size,
            String mime,
            boolean isCatchUp) {
        final long tStart = SystemClock.elapsedRealtime();
        if (!isEnabled()) {
            return PushResult.fail(0L, "disabled");
        }
        if (contentUri == null || shotId == null || displayName == null || size <= 0L) {
            return PushResult.fail(0L, "invalid_args");
        }

        final NetInfo net = inspectNetwork(ctx);
        if (net == null) {
            return PushResult.fail(0L, "no_network");
        }

        final boolean sameLan = net.hasWifi
                && !mLanIp.isEmpty()
                && !mLanSubnet.isEmpty()
                && mLanSubnet.equals(net.localSubnet24);
        final boolean canTailscale = !sameLan
                && net.hasVpn
                && !mTailscaleIp.isEmpty();

        // Determine network fingerprint for passive cooldown reset on network change.
        final String netKey;
        if (sameLan) {
            netKey = "lan:" + net.localSubnet24;
        } else if (canTailscale) {
            netKey = "vpn:" + (net.localSubnet24 != null ? net.localSubnet24 : "cell");
        } else if (net.hasWifi) {
            netKey = "other_wifi:" + (net.localSubnet24 != null ? net.localSubnet24 : "");
        } else if (net.hasCellular) {
            netKey = "cellular";
        } else {
            netKey = "other";
        }

        if (!netKey.equals(mLastLocalSubnet)) {
            mLastLocalSubnet = netKey;
            mLanFailUntilElapsedMs = 0L;
        }

        if (!sameLan && !canTailscale) {
            if (net.hasCellular && !net.hasWifi) {
                return PushResult.fail(0L, "skip_cellular");
            }
            if (net.hasWifi) {
                return PushResult.fail(0L, "skip_other_wifi");
            }
            return PushResult.fail(0L, "skip_non_lan");
        }

        if (tStart < mLanFailUntilElapsedMs) {
            return PushResult.fail(0L, "cooldown");
        }

        final String safeMime = (mime != null && mime.startsWith("image/"))
                ? mime
                : inferMimeFromName(displayName);

        if (sameLan) {
            HttpOutcome primary = httpPushOnce(
                    ctx, mLanIp, mPort, LAN_CONNECT_TIMEOUT_MS, LAN_IO_TIMEOUT_MS,
                    contentUri, shotId, displayName, size, safeMime);
            if (primary.ok) {
                mLanFailUntilElapsedMs = 0L;
                return PushResult.success(SystemClock.elapsedRealtime() - tStart, "lan_ok");
            }
            // Scenario 4: Same-WiFi connect timeout -> one-shot on-demand UDP discovery (150ms).
            if (primary.connectTimedOut && net.broadcastIpv4 != null && !net.broadcastIpv4.isEmpty()) {
                DiscoveredEndpoint found = discoverOnceUdp(net.broadcastIpv4);
                if (found != null && (!found.ip.equals(mLanIp) || found.port != mPort)) {
                    mLanIp = found.ip;
                    mPort = found.port;
                    String newSub = subnet24Of(found.ip);
                    if (!newSub.isEmpty()) {
                        mLanSubnet = newSub;
                    }
                    mConfigDirty = true;
                    HttpOutcome retry = httpPushOnce(
                            ctx, mLanIp, mPort, LAN_CONNECT_TIMEOUT_MS, LAN_IO_TIMEOUT_MS,
                            contentUri, shotId, displayName, size, safeMime);
                    if (retry.ok) {
                        mLanFailUntilElapsedMs = 0L;
                        return PushResult.success(
                                SystemClock.elapsedRealtime() - tStart, "lan_rediscovered_ok");
                    }
                    mLanFailUntilElapsedMs = SystemClock.elapsedRealtime() + LAN_COOLDOWN_MS;
                    return PushResult.fail(
                            SystemClock.elapsedRealtime() - tStart,
                            "rediscovered_" + retry.reason);
                }
            }
            mLanFailUntilElapsedMs = SystemClock.elapsedRealtime() + LAN_COOLDOWN_MS;
            return PushResult.fail(SystemClock.elapsedRealtime() - tStart, primary.reason);
        }

        // Scenario 7: Remote / other WiFi / cellular + active VPN (Tailscale).
        HttpOutcome tsOutcome = httpPushOnce(
                ctx, mTailscaleIp, mPort, TAILSCALE_CONNECT_TIMEOUT_MS, TAILSCALE_IO_TIMEOUT_MS,
                contentUri, shotId, displayName, size, safeMime);
        if (tsOutcome.ok) {
            mLanFailUntilElapsedMs = 0L;
            return PushResult.success(SystemClock.elapsedRealtime() - tStart, "tailscale_ok");
        }
        mLanFailUntilElapsedMs = SystemClock.elapsedRealtime() + LAN_COOLDOWN_MS;
        return PushResult.fail(SystemClock.elapsedRealtime() - tStart, "ts_" + tsOutcome.reason);
    }

    /**
     * Inspect local network transports and WiFi IPv4 /24 prefix via ConnectivityManager only.
     * Zero location permission required (never touches WifiManager).
     */
    private NetInfo inspectNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return null;
            }
            boolean hasWifi = false;
            boolean hasVpn = false;
            boolean hasCellular = false;
            String localIpv4 = null;
            String localSubnet24 = null;
            String broadcastIpv4 = null;

            Network active = cm.getActiveNetwork();
            if (active != null) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                if (caps != null) {
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        hasWifi = true;
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        hasVpn = true;
                    }
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        hasCellular = true;
                    }
                }
                String[] addrInfo = extractPrivateIpv4(cm.getLinkProperties(active));
                if (addrInfo != null) {
                    localIpv4 = addrInfo[0];
                    localSubnet24 = addrInfo[1];
                    broadcastIpv4 = addrInfo[2];
                }
            }

            // When VPN is active, Android's activeNetwork may only expose the tunnel interface.
            // Check underlying WiFi network synchronously (one-shot, no listener/polling)
            // so home WiFi + VPN still prefers physical LAN.
            if (hasVpn && localSubnet24 == null) {
                Network[] all = cm.getAllNetworks();
                if (all != null) {
                    for (Network n : all) {
                        NetworkCapabilities c = cm.getNetworkCapabilities(n);
                        if (c != null && c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            hasWifi = true;
                            String[] addrInfo = extractPrivateIpv4(cm.getLinkProperties(n));
                            if (addrInfo != null) {
                                localIpv4 = addrInfo[0];
                                localSubnet24 = addrInfo[1];
                                broadcastIpv4 = addrInfo[2];
                                break;
                            }
                        }
                    }
                }
            }

            if (!hasWifi && !hasVpn && !hasCellular) {
                return null;
            }
            return new NetInfo(hasWifi, hasVpn, hasCellular, localIpv4, localSubnet24, broadcastIpv4);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Raw java.net.Socket HTTP/1.1 POST (Connection: close) with 64 KiB streaming body.
     * Bypasses Android cleartextTrafficPermitted and avoids OkHttp/HttpURLConnection pools.
     */
    private HttpOutcome httpPushOnce(
            Context ctx,
            String host,
            int port,
            int connectTimeoutMs,
            int ioTimeoutMs,
            Uri contentUri,
            String shotId,
            String displayName,
            long size,
            String mime) {
        Socket sock = null;
        InputStream imgIn = null;
        boolean connected = false;
        try {
            imgIn = ctx.getContentResolver().openInputStream(contentUri);
            if (imgIn == null) {
                return new HttpOutcome(false, false, "open_stream_null");
            }

            sock = new Socket();
            sock.setTcpNoDelay(true);
            sock.connect(new InetSocketAddress(host, port), connectTimeoutMs);
            connected = true;
            sock.setSoTimeout(ioTimeoutMs);

            final long tsMs = System.currentTimeMillis();
            final String authPayload = shotId + "|" + displayName + "|" + size + "|" + tsMs;
            final String authHex = hmacSha256Hex(mToken, authPayload);
            if (authHex == null) {
                return new HttpOutcome(false, false, "hmac_err");
            }

            final StringBuilder hdr = new StringBuilder(384);
            hdr.append("POST /shotclip/v1/push HTTP/1.1\r\n");
            hdr.append("Host: ").append(host).append(':').append(port).append("\r\n");
            hdr.append("Connection: close\r\n");
            hdr.append("Content-Type: ").append(mime).append("\r\n");
            hdr.append("Content-Length: ").append(size).append("\r\n");
            hdr.append("X-ShotClip-Version: ").append(PROTOCOL_VERSION).append("\r\n");
            hdr.append("X-ShotClip-Id: ").append(shotId).append("\r\n");
            hdr.append("X-ShotClip-Name: ").append(displayName).append("\r\n");
            hdr.append("X-ShotClip-Ts: ").append(tsMs).append("\r\n");
            hdr.append("X-ShotClip-Auth: ").append(authHex).append("\r\n");
            hdr.append("\r\n");

            final OutputStream out = sock.getOutputStream();
            out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));

            final byte[] buf = new byte[STREAM_BUF_BYTES];
            long remaining = size;
            int n;
            while (remaining > 0L && (n = imgIn.read(buf, 0, (int) Math.min(buf.length, remaining))) > 0) {
                out.write(buf, 0, n);
                remaining -= n;
            }
            if (remaining != 0L) {
                return new HttpOutcome(false, false, "short_read");
            }
            out.flush();

            final InputStream in = sock.getInputStream();
            final String statusLine = readHttpLine(in);
            if (statusLine == null || !statusLine.contains(" 200 ")) {
                return new HttpOutcome(false, false, "http_" + extractStatusCode(statusLine));
            }

            String ackHeader = null;
            for (int i = 0; i < 64; i++) {
                String line = readHttpLine(in);
                if (line == null || line.isEmpty()) {
                    break;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String hName = line.substring(0, colon).trim();
                    if ("X-ShotClip-Ack".equalsIgnoreCase(hName)) {
                        ackHeader = line.substring(colon + 1).trim();
                    }
                }
            }

            final String expectedAck = hmacSha256Hex(mToken, "ack|" + shotId + "|" + tsMs);
            if (ackHeader == null || expectedAck == null || !constantTimeEquals(ackHeader, expectedAck)) {
                return new HttpOutcome(false, false, "bad_ack");
            }
            return new HttpOutcome(true, false, "ok");
        } catch (SocketTimeoutException ste) {
            return new HttpOutcome(false, !connected, connected ? "io_timeout" : "connect_timeout");
        } catch (IOException ioe) {
            return new HttpOutcome(false, false, connected ? "io_err" : "connect_err");
        } catch (Throwable t) {
            return new HttpOutcome(false, false, "err_" + t.getClass().getSimpleName());
        } finally {
            closeQuietly(imgIn);
            closeQuietly(sock);
        }
    }

    /**
     * One-shot on-demand UDP broadcast probe (150ms total budget).
     * Triggered ONLY when same-WiFi direct connect timed out (DHCP IP drift recovery).
     */
    private DiscoveredEndpoint discoverOnceUdp(String broadcastIp) {
        DatagramSocket ds = null;
        try {
            final String nonce = randomNonceHex(8);
            final String sig = hmacSha256Hex(mToken, "disc|" + nonce);
            if (sig == null) {
                return null;
            }
            final byte[] reqBytes = ("SC_DISCOVER|1|" + nonce + "|" + sig).getBytes(StandardCharsets.UTF_8);

            ds = new DatagramSocket();
            ds.setBroadcast(true);
            final long deadline = SystemClock.elapsedRealtime() + ON_DEMAND_DISCOVER_TIMEOUT_MS;
            ds.setSoTimeout(ON_DEMAND_DISCOVER_TIMEOUT_MS);

            InetAddress bcast = InetAddress.getByName(broadcastIp);
            ds.send(new DatagramPacket(reqBytes, reqBytes.length, bcast, DISCOVER_PORT));

            byte[] rxBuf = new byte[512];
            for (int attempt = 0; attempt < 4; attempt++) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0L) {
                    break;
                }
                ds.setSoTimeout((int) left);
                DatagramPacket pkt = new DatagramPacket(rxBuf, rxBuf.length);
                ds.receive(pkt);
                String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8).trim();
                String[] parts = msg.split("\\|");
                if (parts.length != 6 || !"SC_HERE".equals(parts[0]) || !"1".equals(parts[1])) {
                    continue;
                }
                if (!nonce.equals(parts[2])) {
                    continue;
                }
                String replyIp = parts[3];
                int replyPort = parsePort(parts[4], -1);
                String replySig = parts[5];
                if (replyPort <= 0 || !isPrivateIpv4String(replyIp)) {
                    continue;
                }
                String expectedSig = hmacSha256Hex(
                        mToken, "here|" + nonce + "|" + replyIp + "|" + replyPort);
                if (expectedSig != null && constantTimeEquals(replySig, expectedSig)) {
                    return new DiscoveredEndpoint(replyIp, replyPort);
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        } finally {
            closeQuietly(ds);
        }
    }

    private static String[] extractPrivateIpv4(LinkProperties lp) {
        if (lp == null) {
            return null;
        }
        List<LinkAddress> addrs = lp.getLinkAddresses();
        if (addrs == null) {
            return null;
        }
        for (LinkAddress la : addrs) {
            InetAddress ia = la.getAddress();
            if (!(ia instanceof Inet4Address) || ia.isLoopbackAddress()) {
                continue;
            }
            byte[] b = ia.getAddress();
            if (b == null || b.length != 4) {
                continue;
            }
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            int b2 = b[2] & 0xFF;
            int b3 = b[3] & 0xFF;
            // RFC1918 only (exclude 100.64.0.0/10 Tailscale CGNAT for physical LAN matching).
            boolean rfc1918 = (b0 == 10)
                    || (b0 == 172 && b1 >= 16 && b1 <= 31)
                    || (b0 == 192 && b1 == 168);
            if (!rfc1918) {
                continue;
            }
            String ip = b0 + "." + b1 + "." + b2 + "." + b3;
            String sub24 = b0 + "." + b1 + "." + b2;
            String bcast = computeBroadcastIpv4(b, la.getPrefixLength());
            return new String[]{ip, sub24, bcast};
        }
        return null;
    }

    private static String computeBroadcastIpv4(byte[] ipBytes, int prefixLen) {
        if (prefixLen < 8 || prefixLen > 30) {
            return (ipBytes[0] & 0xFF) + "." + (ipBytes[1] & 0xFF) + "." + (ipBytes[2] & 0xFF) + ".255";
        }
        int ip = ((ipBytes[0] & 0xFF) << 24)
                | ((ipBytes[1] & 0xFF) << 16)
                | ((ipBytes[2] & 0xFF) << 8)
                | (ipBytes[3] & 0xFF);
        int mask = (int) (0xFFFFFFFFL << (32 - prefixLen));
        int bcast = (ip & mask) | (~mask);
        return ((bcast >>> 24) & 0xFF) + "."
                + ((bcast >>> 16) & 0xFF) + "."
                + ((bcast >>> 8) & 0xFF) + "."
                + (bcast & 0xFF);
    }

    private static boolean isPrivateIpv4String(String ip) {
        if (ip == null) {
            return false;
        }
        String[] p = ip.split("\\.");
        if (p.length != 4) {
            return false;
        }
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            int c = Integer.parseInt(p[2]);
            int d = Integer.parseInt(p[3]);
            if (a < 0 || a > 255 || b < 0 || b > 255 || c < 0 || c > 255 || d < 0 || d > 255) {
                return false;
            }
            return a == 10
                    || (a == 172 && b >= 16 && b <= 31)
                    || (a == 192 && b == 168)
                    || (a == 100 && b >= 64 && b <= 127);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String normalizeSubnet24(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        int slash = s.indexOf('/');
        if (slash > 0) {
            s = s.substring(0, slash);
        }
        String[] p = s.split("\\.");
        if (p.length >= 3) {
            return p[0] + "." + p[1] + "." + p[2];
        }
        return s;
    }

    private static String subnet24Of(String ip) {
        if (ip == null) {
            return "";
        }
        String[] p = ip.trim().split("\\.");
        if (p.length == 4) {
            return p[0] + "." + p[1] + "." + p[2];
        }
        return "";
    }

    private static int parsePort(String s, int fallback) {
        try {
            int v = Integer.parseInt(s.trim());
            return (v >= 1 && v <= 65535) ? v : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String inferMimeFromName(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".png")) {
            return "image/png";
        }
        if (lower.endsWith(".webp")) {
            return "image/webp";
        }
        return "image/jpeg";
    }

    private static String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
        int b;
        int count = 0;
        while (count < 4096 && (b = in.read()) != -1) {
            count++;
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                bos.write(b);
            }
        }
        if (count == 0) {
            return null;
        }
        return new String(bos.toByteArray(), StandardCharsets.US_ASCII);
    }

    private static String extractStatusCode(String statusLine) {
        if (statusLine == null) {
            return "eof";
        }
        String[] parts = statusLine.split(" ");
        return parts.length >= 2 ? parts[1] : "bad";
    }

    private static String randomNonceHex(int numBytes) {
        byte[] b = new byte[numBytes];
        SECURE_RANDOM.nextBytes(b);
        return toHexLower(b);
    }

    private static String hmacSha256Hex(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return toHexLower(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String toHexLower(byte[] bytes) {
        char[] hex = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = digits[v >>> 4];
            hex[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(hex);
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
                a.toLowerCase(Locale.US).getBytes(StandardCharsets.UTF_8),
                b.toLowerCase(Locale.US).getBytes(StandardCharsets.UTF_8));
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
