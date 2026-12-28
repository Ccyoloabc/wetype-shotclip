package com.yolo.shotclip;

import android.content.Context;
import android.system.Os;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Zero-permission, zero-polling performance configuration loaded once per process.
 * Reads shotclip_perf.conf from app-specific external storage (imported atomically to
 * filesDir with mode 0600, matching LanPusher) without touching shotclip_lan.conf.
 * When missing, unreadable, malformed, or oversized, silently falls back to defaults
 * (all profiling and optimization flags disabled).
 */
final class PerfConfig {

    static final String CONFIG_FILE_NAME = "shotclip_perf.conf";
    static final int MAX_CONFIG_BYTES = 16 * 1024;

    private static final PerfConfig DEFAULTS = new PerfConfig(
            false, false, false, false,
            false, false, false, false,
            Collections.<String>emptySet(),
            Collections.<String>emptySet());

    private static volatile PerfConfig sCached;

    private final boolean mProfileStartup;
    private final boolean mProfileMemory;
    private final boolean mProfileScreenshot;
    private final boolean mProfileTyping;
    private final boolean mOptFileObserver;
    private final boolean mOptBinderObserver;
    private final boolean mOptDeferStartup;
    private final boolean mOptTrimMemory;
    private final Set<String> mDeferProviders;
    private final Set<String> mDeferLibs;

    private PerfConfig(
            boolean profileStartup,
            boolean profileMemory,
            boolean profileScreenshot,
            boolean profileTyping,
            boolean optFileObserver,
            boolean optBinderObserver,
            boolean optDeferStartup,
            boolean optTrimMemory,
            Set<String> deferProviders,
            Set<String> deferLibs) {
        mProfileStartup = profileStartup;
        mProfileMemory = profileMemory;
        mProfileScreenshot = profileScreenshot;
        mProfileTyping = profileTyping;
        mOptFileObserver = optFileObserver;
        mOptBinderObserver = optBinderObserver;
        mOptDeferStartup = optDeferStartup;
        mOptTrimMemory = optTrimMemory;
        mDeferProviders = Collections.unmodifiableSet(new LinkedHashSet<String>(deferProviders));
        mDeferLibs = Collections.unmodifiableSet(new LinkedHashSet<String>(deferLibs));
    }

    static PerfConfig defaults() {
        return DEFAULTS;
    }

    static PerfConfig loadOnce(Context ctx) {
        if (ctx == null) {
            return DEFAULTS;
        }
        PerfConfig cached = sCached;
        if (cached != null) {
            return cached;
        }
        synchronized (PerfConfig.class) {
            if (sCached != null) {
                return sCached;
            }
            PerfConfig loaded = loadInternal(ctx);
            sCached = loaded;
            return loaded;
        }
    }

    private static PerfConfig loadInternal(Context ctx) {
        try {
            File filesDir = ctx.getFilesDir();
            if (filesDir == null) {
                return DEFAULTS;
            }
            tryImportFromExternal(ctx, filesDir);
            File internalFile = new File(filesDir, CONFIG_FILE_NAME);
            if (!internalFile.exists() || !internalFile.isFile()) {
                return DEFAULTS;
            }
            String text = readFileUtf8Bounded(internalFile);
            return parseText(text);
        } catch (Throwable ignored) {
            return DEFAULTS;
        }
    }

    private static void tryImportFromExternal(Context ctx, File filesDir) {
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
        for (File dir : dirs) {
            if (dir == null) {
                continue;
            }
            File ext = new File(dir, CONFIG_FILE_NAME);
            if (!ext.exists() || !ext.isFile()) {
                continue;
            }
            long len = ext.length();
            if (len <= 0L || len > MAX_CONFIG_BYTES) {
                continue;
            }
            String text = readFileUtf8Bounded(ext);
            if (text == null) {
                continue;
            }
            if (writeAtomic0600(filesDir, text)) {
                try {
                    ext.delete();
                } catch (Throwable ignored) {
                }
                return;
            }
        }
    }

    private static String readFileUtf8Bounded(File f) {
        if (f == null || !f.exists() || !f.isFile()) {
            return null;
        }
        long len = f.length();
        if (len <= 0L || len > MAX_CONFIG_BYTES) {
            return null;
        }
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder((int) Math.min(len, 4096L));
            char[] buf = new char[1024];
            int total = 0;
            int n;
            while ((n = br.read(buf)) > 0) {
                total += n;
                if (total > MAX_CONFIG_BYTES) {
                    return null;
                }
                sb.append(buf, 0, n);
            }
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static boolean writeAtomic0600(File filesDir, String content) {
        byte[] data = content.getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_CONFIG_BYTES) {
            return false;
        }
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
            out.close();
            out = null;
            setOwnerOnly0600(tmp);
            if (!tmp.renameTo(target)) {
                out = new FileOutputStream(target);
                out.write(data);
                out.flush();
                out.close();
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
            if (out != null) {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
            }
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

    static PerfConfig parseText(String content) {
        if (content == null || content.isEmpty()) {
            return DEFAULTS;
        }
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_CONFIG_BYTES) {
            return DEFAULTS;
        }
        boolean profileStartup = false;
        boolean profileMemory = false;
        boolean profileScreenshot = false;
        boolean profileTyping = false;
        boolean optFileObserver = false;
        boolean optBinderObserver = false;
        boolean optDeferStartup = false;
        boolean optTrimMemory = false;
        Set<String> deferProviders = new LinkedHashSet<String>();
        Set<String> deferLibs = new LinkedHashSet<String>();

        String[] lines = content.split("\\r?\\n");
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (i == 0 && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
                line = line.substring(1);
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
            if ("profile_startup".equals(k)) {
                profileStartup = parseBoolStrict(v);
            } else if ("profile_memory".equals(k)) {
                profileMemory = parseBoolStrict(v);
            } else if ("profile_screenshot".equals(k)) {
                profileScreenshot = parseBoolStrict(v);
            } else if ("profile_typing".equals(k)) {
                profileTyping = parseBoolStrict(v);
            } else if ("opt_file_observer".equals(k)) {
                optFileObserver = parseBoolStrict(v);
            } else if ("opt_binder_observer".equals(k)) {
                optBinderObserver = parseBoolStrict(v);
            } else if ("opt_defer_startup".equals(k)) {
                optDeferStartup = parseBoolStrict(v);
            } else if ("opt_trim_memory".equals(k)) {
                optTrimMemory = parseBoolStrict(v);
            } else if ("defer_providers".equals(k)) {
                parseCsvInto(v, deferProviders);
            } else if ("defer_libs".equals(k)) {
                parseCsvInto(v, deferLibs);
            }
        }

        return new PerfConfig(
                profileStartup, profileMemory, profileScreenshot, profileTyping,
                optFileObserver, optBinderObserver, optDeferStartup, optTrimMemory,
                deferProviders, deferLibs);
    }

    private static boolean parseBoolStrict(String value) {
        return "true".equalsIgnoreCase(value) || "1".equals(value);
    }

    private static void parseCsvInto(String csv, Set<String> out) {
        if (csv == null || csv.isEmpty()) {
            return;
        }
        String[] parts = csv.split(",");
        for (String p : parts) {
            String item = p.trim();
            if (!item.isEmpty()) {
                out.add(item);
            }
        }
    }

    boolean profileStartup() {
        return mProfileStartup;
    }

    boolean profileMemory() {
        return mProfileMemory;
    }

    boolean profileScreenshot() {
        return mProfileScreenshot;
    }

    boolean profileTyping() {
        return mProfileTyping;
    }

    boolean optFileObserver() {
        return mOptFileObserver;
    }

    boolean optBinderObserver() {
        return mOptBinderObserver;
    }

    boolean optDeferStartup() {
        return mOptDeferStartup;
    }

    boolean optTrimMemory() {
        return mOptTrimMemory;
    }

    Set<String> deferProviders() {
        return mDeferProviders;
    }

    Set<String> deferLibs() {
        return mDeferLibs;
    }
}
