package com.yolo.shotclip;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.SystemClock;
import android.system.Os;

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
    static final long MAX_CONFIG_BYTES = 16 * 1024L;
    static final int MIN_TOKEN_LEN = 32;
    static final int MAX_TOKEN_LEN = 256;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    // Config loaded once at process start (or imported on screenshot event if missing);
    // owned exclusively by ShotClip-Worker thread.
    private boolean mConfigLoaded = false;
    private boolean mInternalConfigLoaded = false;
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
    // LAN and Tailscale cooldowns are strictly isolated so a Tailscale timeout never poisons LAN.
    private long mLanFailUntilElapsedMs = 0L;
    private long mTsFailUntilElapsedMs = 0L;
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
        final boolean hasValidatedMatchingWifi;
        final boolean hasVpn;
        final boolean hasCellular;
        final String localIpv4;
        final String localSubnet24;
        final String broadcastIpv4;

        NetInfo(boolean hasWifi, boolean hasValidatedMatchingWifi, boolean hasVpn, boolean hasCellular,
                String localIpv4, String localSubnet24, String broadcastIpv4) {
            this.hasWifi = hasWifi;
            this.hasValidatedMatchingWifi = hasValidatedMatchingWifi;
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

    private static final class ParsedConfig {
        boolean enabled = false;
        boolean hasInvalidBool = false;
        boolean hasInvalidPort = false;
        String lanIp = "";
        String lanSubnet = "";
        String tailscaleIp = "";
        int port = DEFAULT_PORT;
        String token = "";
        // Fixed default false per user decision: avoid 5s WeType cloud ghost-overwrite on G15.
        boolean alwaysSetPhoneClipboard = false;
    }

    /**
     * Load shotclip_lan.conf once at startup (zero disk I/O on screenshot hot path once loaded).
     * Non-root / non-debuggable config import: checks app-specific external storage
     * (getExternalFilesDir(null) -> getExternalCacheDir()), validates strictly, atomically
     * writes to getFilesDir()/shotclip_lan.conf (0600), and removes the staging file.
     * Invalid external files are rejected and never overwrite an existing valid internal config.
     */
    void loadConfigOnce(Context ctx) {
        if (mConfigLoaded) {
            return;
        }
        mConfigLoaded = true;
        if (ctx == null) {
            return;
        }
        File internalFile = new File(ctx.getFilesDir(), CONFIG_FILE_NAME);
        tryImportFromExternal(ctx);
        loadInternalConfig(internalFile);
    }

    /**
     * Event-driven fallback called ONLY on confirmed screenshot events when config is still
     * missing at startup. Zero timers, zero polling; O(1) no-op once internal config is loaded.
     */
    void tryReloadIfMissing(Context ctx) {
        if (mInternalConfigLoaded || ctx == null) {
            return;
        }
        File internalFile = new File(ctx.getFilesDir(), CONFIG_FILE_NAME);
        if (!internalFile.exists() || !internalFile.isFile()) {
            tryImportFromExternal(ctx);
        }
        if (internalFile.exists() && internalFile.isFile()) {
            loadInternalConfig(internalFile);
        }
    }

    /**
     * Import shotclip_lan.conf from app-specific external storage (zero extra Android permissions
     * on both Android 10 API 29 and Android 14 API 34 under Scoped Storage / FUSE):
     *   1. ctx.getExternalFilesDir(null)/shotclip_lan.conf
     *      (/storage/emulated/0/Android/data/com.tencent.wetype/files/shotclip_lan.conf)
     *   2. ctx.getExternalCacheDir()/shotclip_lan.conf
     *      (/storage/emulated/0/Android/data/com.tencent.wetype/cache/shotclip_lan.conf)
     */
    private boolean tryImportFromExternal(Context ctx) {
        File extFiles = null;
        File extCache = null;
        try {
            extFiles = ctx.getExternalFilesDir(null);
        } catch (Throwable ignored) {
        }
        try {
            extCache = ctx.getExternalCacheDir();
        } catch (Throwable ignored) {
        }
        File[] dirs = new File[]{extFiles, extCache};
        String[] tags = new String[]{"ext_files", "ext_cache"};

        for (int i = 0; i < dirs.length; i++) {
            File dir = dirs[i];
            if (dir == null) {
                continue;
            }
            File ext = new File(dir, CONFIG_FILE_NAME);
            if (!ext.exists() || !ext.isFile()) {
                continue;
            }
            ParsedConfig parsed = parseConfigFile(ext);
            String err = validateConfig(parsed);
            if (err != null) {
                MainHook.log("LAN config import rejected source=" + tags[i] + " reason=" + err);
                continue;
            }
            if (writeConfigAtomic0600(ctx, parsed)) {
                boolean cleaned = false;
                try {
                    cleaned = ext.delete();
                } catch (Throwable ignored) {
                }
                MainHook.log("LAN config imported source=" + tags[i]
                        + " enabled=" + parsed.enabled
                        + " hasLan=" + (!parsed.lanIp.isEmpty())
                        + " hasTs=" + (!parsed.tailscaleIp.isEmpty())
                        + " port=" + parsed.port
                        + " alwaysClip=" + parsed.alwaysSetPhoneClipboard
                        + " cleaned=" + cleaned);
                return true;
            } else {
                MainHook.log("LAN config import write_failed source=" + tags[i]);
            }
        }
        return false;
    }

    private void loadInternalConfig(File internalFile) {
        if (internalFile == null || !internalFile.exists() || !internalFile.isFile()) {
            mInternalConfigLoaded = false;
            return;
        }
        ParsedConfig parsed = parseConfigFile(internalFile);
        String err = validateConfig(parsed);
        if (err != null) {
            MainHook.log("LAN config load rejected reason=" + err);
            mEnabled = false;
            mInternalConfigLoaded = false;
            return;
        }
        mEnabled = parsed.enabled;
        mLanIp = parsed.lanIp;
        mLanSubnet = parsed.lanSubnet;
        mTailscaleIp = parsed.tailscaleIp;
        mPort = parsed.port;
        mToken = parsed.token;
        mAlwaysSetPhoneClipboard = parsed.alwaysSetPhoneClipboard;
        mInternalConfigLoaded = true;
        MainHook.log("LAN config loaded enabled=" + mEnabled
                + " hasLan=" + (!mLanIp.isEmpty())
                + " hasTs=" + (!mTailscaleIp.isEmpty())
                + " port=" + mPort
                + " alwaysClip=" + mAlwaysSetPhoneClipboard);
    }

    private static ParsedConfig parseConfigFile(File f) {
        if (f == null || !f.exists() || !f.isFile()) {
            return null;
        }
        long len = f.length();
        if (len <= 0L || len > MAX_CONFIG_BYTES) {
            return null;
        }
        ParsedConfig cfg = new ParsedConfig();
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            boolean firstLine = true;
            while ((line = br.readLine()) != null) {
                if (firstLine) {
                    firstLine = false;
                    if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                        line = line.substring(1);
                    }
                }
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
                    if ("true".equalsIgnoreCase(v) || "1".equals(v)) {
                        cfg.enabled = true;
                    } else if ("false".equalsIgnoreCase(v) || "0".equals(v)) {
                        cfg.enabled = false;
                    } else {
                        cfg.hasInvalidBool = true;
                    }
                } else if ("lan_ip".equals(k)) {
                    cfg.lanIp = v;
                } else if ("lan_subnet".equals(k)) {
                    cfg.lanSubnet = normalizeSubnet24(v);
                } else if ("tailscale_ip".equals(k)) {
                    cfg.tailscaleIp = v;
                } else if ("port".equals(k)) {
                    int p = parsePort(v, -1);
                    if (p < 0) {
                        cfg.hasInvalidPort = true;
                    } else {
                        cfg.port = p;
                    }
                } else if ("token".equals(k)) {
                    cfg.token = v;
                } else if ("always_set_phone_clipboard".equals(k)) {
                    if ("true".equalsIgnoreCase(v) || "1".equals(v)) {
                        cfg.alwaysSetPhoneClipboard = true;
                    } else if ("false".equalsIgnoreCase(v) || "0".equals(v)) {
                        cfg.alwaysSetPhoneClipboard = false;
                    } else {
                        cfg.hasInvalidBool = true;
                    }
                }
            }
            if (cfg.lanSubnet.isEmpty() && !cfg.lanIp.isEmpty()) {
                cfg.lanSubnet = subnet24Of(cfg.lanIp);
            }
            return cfg;
        } catch (Throwable ignored) {
            return null;
        } finally {
            closeQuietly(br);
        }
    }

    private static String validateConfig(ParsedConfig cfg) {
        if (cfg == null) {
            return "unreadable_or_size";
        }
        if (cfg.hasInvalidBool) {
            return "bad_bool";
        }
        if (cfg.hasInvalidPort || cfg.port < 1 || cfg.port > 65535) {
            return "bad_port";
        }
        if (!isValidToken(cfg.token)) {
            return "bad_token";
        }
        if (cfg.lanIp.isEmpty() && cfg.tailscaleIp.isEmpty()) {
            return "no_endpoint";
        }
        if (!cfg.lanIp.isEmpty() && !isPrivateIpv4String(cfg.lanIp)) {
            return "bad_lan_ip";
        }
        if (!cfg.tailscaleIp.isEmpty() && !isPrivateIpv4String(cfg.tailscaleIp)) {
            return "bad_ts_ip";
        }
        if (!cfg.lanSubnet.isEmpty() && !isValidSubnet24(cfg.lanSubnet)) {
            return "bad_lan_subnet";
        }
        return null;
    }

    private static boolean isValidToken(String token) {
        if (token == null) {
            return false;
        }
        int len = token.length();
        if (len < MIN_TOKEN_LEN || len > MAX_TOKEN_LEN) {
            return false;
        }
        for (int i = 0; i < len; i++) {
            char c = token.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'z')
                    || (c >= 'A' && c <= 'Z')
                    || c == '_' || c == '-' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static boolean isValidSubnet24(String subnet) {
        if (subnet == null) {
            return false;
        }
        String[] p = subnet.split("\\.");
        if (p.length != 3) {
            return false;
        }
        try {
            int a = Integer.parseInt(p[0]);
            int b = Integer.parseInt(p[1]);
            int c = Integer.parseInt(p[2]);
            return a >= 0 && a <= 255 && b >= 0 && b <= 255 && c >= 0 && c <= 255;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean writeConfigAtomic0600(Context ctx, ParsedConfig cfg) {
        if (ctx == null || cfg == null) {
            return false;
        }
        StringBuilder sb = new StringBuilder(256);
        sb.append("enabled=").append(cfg.enabled).append('\n');
        sb.append("lan_ip=").append(cfg.lanIp).append('\n');
        sb.append("lan_subnet=").append(cfg.lanSubnet).append('\n');
        sb.append("tailscale_ip=").append(cfg.tailscaleIp).append('\n');
        sb.append("port=").append(cfg.port).append('\n');
        sb.append("token=").append(cfg.token).append('\n');
        sb.append("always_set_phone_clipboard=").append(cfg.alwaysSetPhoneClipboard).append('\n');
        byte[] data = sb.toString().getBytes(StandardCharsets.UTF_8);

        File filesDir = ctx.getFilesDir();
        File target = new File(filesDir, CONFIG_FILE_NAME);
        File tmp = new File(filesDir, CONFIG_FILE_NAME + ".tmp");
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(data);
            out.flush();
            try {
                out.getFD().sync();
            } catch (Throwable ignored) {
            }
            closeQuietly(out);
            out = null;
            setOwnerOnly0600(tmp);
            if (!tmp.renameTo(target)) {
                out = new FileOutputStream(target);
                out.write(data);
                out.flush();
                closeQuietly(out);
                out = null;
                try {
                    tmp.delete();
                } catch (Throwable ignored) {
                }
            }
            setOwnerOnly0600(target);
            return true;
        } catch (Throwable ignored) {
            try {
                tmp.delete();
            } catch (Throwable ignored2) {
            }
            return false;
        } finally {
            closeQuietly(out);
        }
    }

    private static void setOwnerOnly0600(File f) {
        if (f == null) {
            return;
        }
        try {
            Os.chmod(f.getAbsolutePath(), 0600);
            return;
        } catch (Throwable ignored) {
        }
        try {
            f.setReadable(false, false);
            f.setWritable(false, false);
            f.setExecutable(false, false);
            f.setReadable(true, true);
            f.setWritable(true, true);
        } catch (Throwable ignored) {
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
        ParsedConfig cfg = new ParsedConfig();
        cfg.enabled = mEnabled;
        cfg.lanIp = mLanIp;
        cfg.lanSubnet = mLanSubnet;
        cfg.tailscaleIp = mTailscaleIp;
        cfg.port = mPort;
        cfg.token = mToken;
        cfg.alwaysSetPhoneClipboard = mAlwaysSetPhoneClipboard;
        if (writeConfigAtomic0600(ctx, cfg)) {
            mConfigDirty = false;
        }
    }

    /**
     * Attempt to push screenshot directly to G15 over physical LAN or Tailscale VPN.
     * Runs synchronously on ShotClip-Worker with strict short timeouts.
     */
    private interface InputOpener { InputStream open() throws IOException; }

    PushResult tryPushFile(Context ctx, final File file, String shotId, String displayName, long size, String mime) {
        if (file == null || !file.isFile() || !file.canRead() || size <= 0L) return PushResult.fail(0L, "invalid_file");
        return tryPushWithOpener(ctx, new InputOpener() { @Override public InputStream open() throws IOException { return new FileInputStream(file); } }, shotId, displayName, size, mime);
    }

    PushResult tryPush(final Context ctx, final Uri contentUri, String shotId, String displayName, long size, String mime, boolean isCatchUp) {
        if (ctx == null || contentUri == null) return PushResult.fail(0L, "invalid_args");
        return tryPushWithOpener(ctx, new InputOpener() { @Override public InputStream open() throws IOException { return ctx.getContentResolver().openInputStream(contentUri); } }, shotId, displayName, size, mime);
    }

    private PushResult tryPushWithOpener(Context ctx, InputOpener opener, String shotId, String displayName, long size, String mime) {
        final long tStart = SystemClock.elapsedRealtime();
        if (!isEnabled()) {
            return PushResult.fail(0L, "disabled");
        }
        if (opener == null || shotId == null || displayName == null || size <= 0L) {
            return PushResult.fail(0L, "invalid_args");
        }

        final NetInfo net = inspectNetwork(ctx);
        if (net == null) {
            return PushResult.fail(0L, "no_network");
        }

        final boolean sameLan = net.hasValidatedMatchingWifi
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
            mTsFailUntilElapsedMs = 0L;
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

        final String safeMime = (mime != null && mime.startsWith("image/"))
                ? mime
                : inferMimeFromName(displayName);

        // Always prioritize direct LAN push whenever a validated matching WiFi network exists,
        // regardless of whether a VPN (e.g. Clash Meta TUN) is currently the active network.
        if (sameLan) {
            if (tStart < mLanFailUntilElapsedMs) {
                return PushResult.fail(0L, "cooldown");
            }
            HttpOutcome primary = httpPushOnce(
                    ctx, mLanIp, mPort, LAN_CONNECT_TIMEOUT_MS, LAN_IO_TIMEOUT_MS,
                    opener, shotId, displayName, size, safeMime);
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
                            opener, shotId, displayName, size, safeMime);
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
        // Uses isolated Tailscale cooldown so Tailscale failures can never poison direct LAN push.
        if (tStart < mTsFailUntilElapsedMs) {
            return PushResult.fail(0L, "cooldown");
        }
        HttpOutcome tsOutcome = httpPushOnce(
                ctx, mTailscaleIp, mPort, TAILSCALE_CONNECT_TIMEOUT_MS, TAILSCALE_IO_TIMEOUT_MS,
                opener, shotId, displayName, size, safeMime);
        if (tsOutcome.ok) {
            mTsFailUntilElapsedMs = 0L;
            return PushResult.success(SystemClock.elapsedRealtime() - tStart, "tailscale_ok");
        }
        mTsFailUntilElapsedMs = SystemClock.elapsedRealtime() + LAN_COOLDOWN_MS;
        return PushResult.fail(SystemClock.elapsedRealtime() - tStart, "ts_" + tsOutcome.reason);
    }

    /**
     * Inspect local network transports and WiFi IPv4 /24 prefix via ConnectivityManager only.
     * Enumerates cm.getAllNetworks() synchronously (one-shot, zero polling/timers/listeners,
     * zero location permission, never touches WifiManager) to find any VALIDATED WiFi network
     * matching configured lan_subnet even when a VPN (e.g. Clash Meta TUN 172.19.0.1/30) is
     * the active default network. Never extracts localSubnet24 from VPN interfaces.
     */
    @SuppressWarnings("deprecation")
    private NetInfo inspectNetwork(Context ctx) {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) {
                return null;
            }
            boolean hasWifi = false;
            boolean hasValidatedMatchingWifi = false;
            boolean hasVpn = false;
            boolean hasCellular = false;
            String matchedIpv4 = null;
            String matchedSubnet24 = null;
            String matchedBroadcast = null;
            String fallbackWifiIpv4 = null;
            String fallbackWifiSubnet24 = null;
            String fallbackWifiBroadcast = null;
            boolean fallbackWifiValidated = false;

            Network[] all = cm.getAllNetworks();
            if (all != null) {
                for (Network n : all) {
                    if (n == null) {
                        continue;
                    }
                    NetworkCapabilities c = cm.getNetworkCapabilities(n);
                    if (c == null) {
                        continue;
                    }
                    if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                        hasVpn = true;
                    }
                    if (c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                        hasCellular = true;
                    }
                    if (c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        hasWifi = true;
                        boolean validated = c.hasCapability(
                                NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                        String[] addrInfo = extractPrivateIpv4(cm.getLinkProperties(n));
                        if (addrInfo != null) {
                            if (validated
                                    && !mLanSubnet.isEmpty()
                                    && mLanSubnet.equals(addrInfo[1])) {
                                hasValidatedMatchingWifi = true;
                                matchedIpv4 = addrInfo[0];
                                matchedSubnet24 = addrInfo[1];
                                matchedBroadcast = addrInfo[2];
                            } else if (fallbackWifiSubnet24 == null
                                    || (validated && !fallbackWifiValidated)) {
                                fallbackWifiIpv4 = addrInfo[0];
                                fallbackWifiSubnet24 = addrInfo[1];
                                fallbackWifiBroadcast = addrInfo[2];
                                fallbackWifiValidated = validated;
                            }
                        }
                    }
                }
            }

            // Fallback to getActiveNetwork() only if getAllNetworks() yielded no transports.
            if (!hasWifi && !hasVpn && !hasCellular) {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null) {
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                            hasVpn = true;
                        }
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                            hasCellular = true;
                        }
                        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            hasWifi = true;
                            boolean validated = caps.hasCapability(
                                    NetworkCapabilities.NET_CAPABILITY_VALIDATED);
                            String[] addrInfo = extractPrivateIpv4(cm.getLinkProperties(active));
                            if (addrInfo != null) {
                                if (validated
                                        && !mLanSubnet.isEmpty()
                                        && mLanSubnet.equals(addrInfo[1])) {
                                    hasValidatedMatchingWifi = true;
                                    matchedIpv4 = addrInfo[0];
                                    matchedSubnet24 = addrInfo[1];
                                    matchedBroadcast = addrInfo[2];
                                } else {
                                    fallbackWifiIpv4 = addrInfo[0];
                                    fallbackWifiSubnet24 = addrInfo[1];
                                    fallbackWifiBroadcast = addrInfo[2];
                                }
                            }
                        }
                    }
                }
            }

            if (!hasWifi && !hasVpn && !hasCellular) {
                return null;
            }
            final String localIpv4 = hasValidatedMatchingWifi ? matchedIpv4 : fallbackWifiIpv4;
            final String localSubnet24 = hasValidatedMatchingWifi ? matchedSubnet24 : fallbackWifiSubnet24;
            final String broadcastIpv4 = hasValidatedMatchingWifi ? matchedBroadcast : fallbackWifiBroadcast;
            return new NetInfo(
                    hasWifi,
                    hasValidatedMatchingWifi,
                    hasVpn,
                    hasCellular,
                    localIpv4,
                    localSubnet24,
                    broadcastIpv4);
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
            InputOpener opener,
            String shotId,
            String displayName,
            long size,
            String mime) {
        Socket sock = null;
        InputStream imgIn = null;
        boolean connected = false;
        try {
            imgIn = opener.open();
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
