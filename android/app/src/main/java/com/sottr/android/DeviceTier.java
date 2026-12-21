package com.sottr.android;

import android.app.ActivityManager;
import android.content.Context;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * lowend-v1 device tier: RAM + GPU name -> weak / mid / high, used for
 * tiered untouched defaults and the Smooth/Low-end Auto decision.
 *
 * GPU name sources, in order: the KGSL sysfs model (Adreno phones),
 * a throwaway 1x1 EGL/GLES context's GL_RENDERER (Mali / Xclipse /
 * Immortalis / PowerVR), then Build SoC/hardware strings. Any failure
 * leaves the GPU "unknown": unknown is never auto-low-end (the player
 * can still force Smooth/Low-end On), and unknown with >9 GiB RAM
 * counts as not-weak for the flagship 60 FPS untouched default.
 *
 * Weak (auto low-end at any RAM): Adreno 5xx/6xx, Mali-G52/G57/G68/
 * G610/G615, any Xclipse. Mid (auto low-end only at <=9 GiB RAM):
 * Adreno 7xx, Mali-G7x/G710/G715, Immortalis-G715. High: Adreno 8xx,
 * Mali/Immortalis-G720/G925 and newer named parts. Everything else
 * named but unlisted is unknown, not guessed.
 */
final class DeviceTier {
    static final int GPU_UNKNOWN = 0, GPU_WEAK = 1, GPU_MID = 2, GPU_HIGH = 3;
    static final long GIB = 1L << 30;

    final long ramBytes;
    final String gpuName;
    final int gpuClass;

    private DeviceTier(long ramBytes, String gpuName, int gpuClass) {
        this.ramBytes = ramBytes;
        this.gpuName = gpuName;
        this.gpuClass = gpuClass;
    }

    private static DeviceTier cached;

    static synchronized DeviceTier detect(Context ctx) {
        if (cached != null) return cached;
        long ram = 0;
        try {
            ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                ram = mi.totalMem;
            }
        } catch (Throwable ignored) { }
        String gpu = readSmall(new File("/sys/class/kgsl/kgsl-3d0/gpu_model"));
        if (gpu.isEmpty()) gpu = eglRenderer();
        if (gpu.isEmpty()) {
            String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : null;
            gpu = soc != null && !soc.isEmpty() ? soc
                    : Build.HARDWARE != null ? Build.HARDWARE : "";
        }
        if (gpu.isEmpty()) gpu = "unknown";
        cached = new DeviceTier(ram, gpu, classify(gpu));
        return cached;
    }

    /** Flagship/high-end for untouched defaults: >9 GiB and not weak. */
    boolean highEnd() {
        return ramBytes > 9 * GIB && gpuClass != GPU_WEAK;
    }

    /**
     * Smooth/Low-end Auto decision + reason token for the log.
     * Returns null when Auto does not trigger.
     */
    String autoLowEndReason() {
        if (ramBytes > 0 && ramBytes <= 13 * GIB / 2) return "ram<=6.5GiB"; // 6.5 GiB
        if (gpuClass == GPU_WEAK) return "weak-gpu";
        if (ramBytes > 0 && ramBytes <= 9 * GIB && gpuClass == GPU_MID) return "ram<=9GiB+mid-gpu";
        return null;
    }

    static int classify(String raw) {
        if (raw == null) return GPU_UNKNOWN;
        String s = raw.toLowerCase(Locale.ROOT);
        if (s.contains("xclipse")) return GPU_WEAK;
        int adreno = modelAfter(s, "adreno");
        if (adreno >= 500 && adreno < 700) return GPU_WEAK;
        if (adreno >= 700 && adreno < 800) return GPU_MID;
        if (adreno >= 800) return GPU_HIGH;
        if (s.contains("mali") || s.contains("immortalis")) {
            int g = modelAfter(s, "-g");
            if (g == 52 || g == 57 || g == 68 || g == 610 || g == 615) return GPU_WEAK;
            if (g >= 720) return GPU_HIGH;              // G720/G925/Immortalis flagships
            if (g == 710 || g == 715 || (g >= 70 && g < 80)) return GPU_MID; // G71..G78, G710, G715
            return GPU_UNKNOWN;
        }
        return GPU_UNKNOWN;
    }

    /** First integer after {@code key} ("adreno (tm) 825" -> 825), -1 if none. */
    private static int modelAfter(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) return -1;
        i += key.length();
        while (i < s.length() && !Character.isDigit(s.charAt(i))) i++;
        if (i >= s.length()) return -1;
        int v = 0;
        while (i < s.length() && Character.isDigit(s.charAt(i))) {
            v = v * 10 + (s.charAt(i) - '0');
            i++;
        }
        return v;
    }

    private static String readSmall(File f) {
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] b = new byte[256];
            int n = fis.read(b);
            return n > 0 ? new String(b, 0, n, StandardCharsets.UTF_8).trim() : "";
        } catch (Throwable t) {
            return "";
        }
    }

    /** GL_RENDERER via a 1x1 pbuffer; "" on any failure. Cached by detect(). */
    private static String eglRenderer() {
        EGLDisplay dpy = EGL14.EGL_NO_DISPLAY;
        EGLContext ctx = EGL14.EGL_NO_CONTEXT;
        EGLSurface surf = EGL14.EGL_NO_SURFACE;
        try {
            dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (dpy == EGL14.EGL_NO_DISPLAY) return "";
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(dpy, ver, 0, ver, 1)) return "";
            int[] cfgAttr = {EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_NONE};
            EGLConfig[] cfgs = new EGLConfig[1];
            int[] nCfg = new int[1];
            if (!EGL14.eglChooseConfig(dpy, cfgAttr, 0, cfgs, 0, 1, nCfg, 0) || nCfg[0] < 1)
                return "";
            int[] ctxAttr = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            ctx = EGL14.eglCreateContext(dpy, cfgs[0], EGL14.EGL_NO_CONTEXT, ctxAttr, 0);
            if (ctx == EGL14.EGL_NO_CONTEXT) return "";
            int[] surfAttr = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
            surf = EGL14.eglCreatePbufferSurface(dpy, cfgs[0], surfAttr, 0);
            if (surf == EGL14.EGL_NO_SURFACE) return "";
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) return "";
            String r = GLES20.glGetString(GLES20.GL_RENDERER);
            return r != null ? r.trim() : "";
        } catch (Throwable t) {
            return "";
        } finally {
            try {
                if (dpy != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE,
                            EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (surf != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, surf);
                    if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx);
                    EGL14.eglTerminate(dpy);
                }
            } catch (Throwable ignored) { }
        }
    }
}
