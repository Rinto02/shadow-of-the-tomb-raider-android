package com.sottr.android;

import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.hardware.input.InputManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.RelativeLayout;
import android.widget.TextView;

import org.libsdl.app.SDLActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

/**
 * Runs Shadow of the Tomb Raider via clean-room on-device precompiled AOT only (no JIT during gameplay):
 * SDL3 hosts the Vulkan surface, input and audio; the game library (dual-dxvk-v2:
 * libmain.so = DXVK 3.2.1 for an imported custom driver that passes the launch
 * preflight, libmain19.so = DXVK-Native 1.9.2b otherwise) hosts the Win64 runtime, Cranelift ARM64
 * AOT compiler, WASAPI audio sink, libadrenotools Vulkan loader, and Direct3D 11 via DXVK.
 */
public class SottrActivity extends SDLActivity {
    /** Split perf switch: intent extra wins, else saved pref (inheriting legacy master). */
    private static boolean perfExtra(android.content.Intent in, SharedPreferences prefs,
                                     String extra, String prefKey) {
        if (in != null && in.hasExtra(extra)) return in.getBooleanExtra(extra, true);
        return Launcher.perfPref(prefs, prefKey);
    }
    private TouchOverlay padView; // NativePadView (default) or Classic PadView
    private HudView hudView;
    private String touchLayout = Launcher.TOUCH_LAYOUT_NATIVE;
    private boolean padPopup = true;
    private TextView padPopupView;
    private InputManager inputManager;
    private final java.util.Map<Integer, String> knownPads = new java.util.HashMap<>();
    private final Handler padHandler = new Handler(Looper.getMainLooper());
    private final Runnable hidePadPopup = () -> {
        if (padPopupView != null) padPopupView.setVisibility(View.GONE);
    };
    private final InputManager.InputDeviceListener gamepadListener = new InputManager.InputDeviceListener() {
        @Override public void onInputDeviceAdded(int deviceId) {
            InputDevice d = InputDevice.getDevice(deviceId);
            // Notification unchanged (uinput-xiaomi included); visibility
            // is classified separately in PadView.hidesTouch().
            if (PadView.isRealGamepad(d)) {
                String name = PadView.gamepadName(d);
                if (name == null) name = getString(R.string.gamepad_generic);
                knownPads.put(deviceId, name);
                showPadPopup(getString(R.string.gamepad_connected, name));
            }
            refreshTouchVisibility("device-added-" + deviceId);
        }
        @Override public void onInputDeviceRemoved(int deviceId) {
            String name = knownPads.remove(deviceId);
            if (name != null) showPadPopup(getString(R.string.gamepad_disconnected, name));
            refreshTouchVisibility("device-removed-" + deviceId);
        }
        @Override public void onInputDeviceChanged(int deviceId) {
            refreshTouchVisibility("device-changed-" + deviceId);
        }
    };
    private final Runnable touchStartupConfirm = () -> refreshTouchVisibility("startup-confirm");

    private void touchLog(String s) {
        android.util.Log.i("SOTTRRecomp", s);
        try { nativeTouchLog(s); } catch (Throwable ignored) { }
    }

    /** touch-gamepad-hide-v1: event-driven, no polling. Touch always
     *  on from start; hide only while a real external pad is present,
     *  restore on disconnect. HUD/notification stay. */
    private void refreshTouchVisibility(String why) {
        if (padView == null) return;
        int externalPads = 0;
        for (InputDevice d : PadView.touchVisibilityCandidates()) {
            if (PadView.hidesTouch(d)) externalPads++;
            touchLog("[touch] touch-gamepad-hide-v1 device " + PadView.touchDeviceDiagnostic(d)
                    + " reason=" + why);
        }
        padView.setHiddenForGamepad(externalPads > 0, why);
        touchLog("[touch] touch-gamepad-hide-v1 decision reason=" + why
                + " external-pads=" + externalPads
                + " touch=" + (externalPads > 0 ? "hidden" : "visible")
                + " layout=" + touchLayout + " state=" + padView.stateName());
    }

    @Override protected void onResume() {
        super.onResume();
        // sottr-rumble-v1: poll only while resumed; tick() also gates on focus.
        rumbleResumed = true;
        rumbleHandler.removeCallbacks(rumblePoll);
        rumbleHandler.post(rumblePoll);
        refreshTouchVisibility("resume");
    }

    @Override protected void onPause() {
        // No owner/axis/key may survive into the background.
        if (padView != null) padView.clearInput("pause");
        // sottr-rumble-v1: no vibration in the background, whatever the motors say.
        rumbleResumed = false;
        rumbleHandler.removeCallbacks(rumblePoll);
        stopRumble();
        super.onPause();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) refreshTouchVisibility("focus-gained");
        else if (padView != null) padView.clearInput("focus loss");
        rumbleFocused = hasFocus;          // sottr-rumble-v1
        if (!hasFocus) stopRumble();
    }

    /** Gamepad connected/disconnected name popup, top-right under the HUD pill. */
    private void showPadPopup(String text) {
        if (!padPopup || padPopupView == null) return;
        padPopupView.setText(text);
        padPopupView.setVisibility(View.VISIBLE);
        padPopupView.bringToFront();
        padHandler.removeCallbacks(hidePadPopup);
        padHandler.postDelayed(hidePadPopup, 4000);
    }
    private LinearLayout bootOverlay;
    private TextView bootTitleView, bootSubView;
    private final Handler bootHandler = new Handler(Looper.getMainLooper());
    private final Runnable bootPoll = new Runnable() {
        @Override public void run() {
            if (bootOverlay == null) return;
            long[] st = null;
            try { st = nativeBootStats(); } catch (Throwable ignored) { }
            if (st != null && st.length >= 3) {
                if (st[2] > 0) {
                    bootOverlay.setVisibility(View.GONE);
                    return;
                }
                long comp = st[0], cached = st[1];
                if (st.length >= 6 && st[4] > 0 && st[5] == 0) {
                    bootSubView.setText(getString(R.string.boot_aot_compiling, st[3], st[4]));
                } else if (comp > 0) {
                    bootSubView.setText(getString(R.string.boot_jit_compiling, comp, cached));
                } else if (cached > 0) {
                    bootSubView.setText(getString(R.string.boot_jit_cached, cached));
                }
            }
            bootHandler.postDelayed(this, 400);
        }
    };

    /* dual-dxvk-v2 (branch modern-dxvk, adapted from ROTTR): two complete
     * game libraries ship in the APK.
     *   libmain.so   = DXVK 3.2.1, only for an imported custom driver
     *                  that PASSES the launch preflight below
     *   libmain19.so = DXVK-Native 1.9.2b, for System / Auto / bundled
     *                  Turnip, and for an imported driver the preflight
     *                  rejects (that driver is still loaded; only the
     *                  D3D11 backend falls back)
     * Why the preflight: in CI #119 an imported Turnip without
     * VK_KHR_load_store_op_none got 3.2.1 on selection alone, DXVK
     * skipped the device, and factory creation crashed on no adapters.
     * libvkpreflight.so now opens the imported driver once, before any
     * game library loads, and checks it against the full DXVK 3.2.1
     * requirements (the EXT load-store-op-none alias counts: DXVK is
     * patched to use it). The opened driver stays open in that library
     * and vk_driver.cpp reuses its vkGetInstanceProcAddr instead of
     * opening the driver a second time.
     * Decided once and cached, before the libraries load; the game process
     * is killed in onDestroy, so a changed driver takes effect on the next
     * start. The launcher intent wins: it says exactly "custom" only when
     * findSelected() resolved a real import, so a stale "custom:<deleted>"
     * pref can never select 3.2.1. Without an intent extra, the saved
     * selection is resolved the same way. The candidate is resolved ONCE
     * here and reused by the env block in onCreate, so the driver that
     * was preflighted is exactly the driver native code is told to load.
     * Any preflight failure at all (library missing, JNI error, malformed
     * answer) is a loud fallback to 1.9, never a crash and never 3.2.1
     * on an unchecked driver. Residual limit: if a driver that passed
     * somehow fails the native adapter probe, 3.2.1 is already loaded
     * and vk_driver.cpp falls back to System, loudly. */
    private Boolean modernDxvk;
    private boolean driverSelectionResolved;
    private String intentVkMode;
    private VulkanDriverManager.CustomDriver customCandidate;
    private String dxvkPreflightLine;

    /* libvkpreflight.so (android/native/vk_preflight.cpp): returns
     * "1\t<line>" (pass, DXVK 3.2.1) or "0\t<line>" (fallback, 1.9),
     * the line starting "dual-dxvk-v2 preflight=pass|fallback
     * backend=... load-store=khr|ext|none ...". */
    private native String nativeDxvkPreflight(String tempDir, String mesaCacheDir,
                                               String driverDir, String driverLib);

    private VulkanDriverManager.CustomDriver resolveCustomCandidate() {
        if (!driverSelectionResolved) {
            driverSelectionResolved = true;
            android.content.Intent in = getIntent();
            intentVkMode = in != null ? in.getStringExtra("vk_driver") : null;
            if ("custom".equals(intentVkMode)) {
                String dir = in.getStringExtra("vk_dir");
                String lib = in.getStringExtra("vk_lib");
                if (dir != null && !dir.isEmpty() && lib != null && !lib.isEmpty()) {
                    String name = in.getStringExtra("vk_name");
                    customCandidate = new VulkanDriverManager.CustomDriver(
                            new File(dir).getName(), name != null ? name : lib, dir, lib);
                }
                // "custom" without dir/lib is malformed, not a candidate:
                // no preflight, 1.9, and the env block passes the mode
                // through exactly as before (native sees no dir/lib and
                // takes its Auto branch).
            } else if (intentVkMode == null) {
                customCandidate = VulkanDriverManager.findSelected(this,
                        getSharedPreferences(Launcher.PREFS, MODE_PRIVATE));
            }
            // Any other intent mode (system / turnip / auto / stale
            // "custom:<deleted>") is deliberately not a candidate, even
            // if the saved pref still points at an import.
        }
        return customCandidate;
    }

    private void writeLastDxvkPreflight(VulkanDriverManager.CustomDriver cd, String line) {
        // user/last_dxvk_preflight.txt, read by the launcher diagnostic
        // header. Written on EVERY launch, skipped ones included, so a
        // System launch never leaves an older custom result looking
        // current; dir/lib are recorded so the header can label a result
        // recorded for another driver as stale. A write failure only
        // loses the header line, never the launch.
        try {
            android.content.Intent in = getIntent();
            String userExtra = in != null ? in.getStringExtra("user_dir") : null;
            File user = userExtra != null ? new File(userExtra) : Launcher.userDir(this);
            user.mkdirs();
            String text = "driver-dir=" + (cd != null ? cd.dirPath : "-") + "\n"
                    + "driver-lib=" + (cd != null ? cd.libName : "-") + "\n"
                    + line + "\n";
            try (FileOutputStream out = new FileOutputStream(
                    new File(user, "last_dxvk_preflight.txt"))) {
                out.write(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w("SOTTRRecomp", "[driver] dual-dxvk-v2 could not write last_dxvk_preflight.txt: " + t);
        }
    }

    private boolean useModernDxvk() {
        if (modernDxvk == null) {
            VulkanDriverManager.CustomDriver cd = resolveCustomCandidate();
            if (cd == null) {
                modernDxvk = false;
                dxvkPreflightLine = "dual-dxvk-v2 preflight=skipped backend=dxvk-native-1.9 reason=not-imported-driver";
            } else {
                try {
                    // Same dirs the env block hands native code, so the
                    // preflight opens the driver exactly where and how
                    // the game would have.
                    File vkTmp = new File(getCacheDir(), "adrenotools");
                    vkTmp.mkdirs();
                    File mesaCache = new File(getCacheDir(), "mesa_cache");
                    mesaCache.mkdirs();
                    System.loadLibrary("vkpreflight");
                    String result = nativeDxvkPreflight(vkTmp.getAbsolutePath(),
                            mesaCache.getAbsolutePath(), cd.dirPath, cd.libName);
                    int tab = result != null ? result.indexOf('\t') : -1;
                    String line = tab > 0 ? result.substring(tab + 1) : "";
                    line = line.replace('\n', ' ').replace('\r', ' ').trim();
                    if (tab != 1 || (result.charAt(0) != '1' && result.charAt(0) != '0')
                            || !line.startsWith("dual-dxvk-v2 preflight=")) {
                        throw new IllegalStateException("malformed preflight result: " + result);
                    }
                    modernDxvk = result.charAt(0) == '1';
                    dxvkPreflightLine = line;
                } catch (Throwable t) {
                    modernDxvk = false;
                    dxvkPreflightLine = "dual-dxvk-v2 preflight=fallback backend=dxvk-native-1.9 reason=preflight-error error="
                            + String.valueOf(t).replaceAll("\\s+", "_");
                }
            }
            Log.i("SOTTRRecomp", "[driver] " + dxvkPreflightLine);
            writeLastDxvkPreflight(cd, dxvkPreflightLine);
        }
        return modernDxvk;
    }

    /* dual-dxvk-v2: cache namespace for the modern backend only. A custom
     * import lives in filesDir/drivers/drv_<import time>/, so its directory
     * name is already a stable, unique per-import id: re-importing a driver
     * gets a fresh 3.2.1 shader cache instead of trusting a blob an earlier
     * build of it wrote. (ROTTR's driver-cache-v1 re-namespacing of the 1.9
     * and Mesa caches is deliberately NOT imported: the released 1.9 cache
     * locations stay exactly where v1.1.0 left them.) */
    private static String modernCacheKey(String customDir) {
        String base = customDir != null ? new File(customDir).getName() : "";
        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        if (base.isEmpty() || ".".equals(base) || "..".equals(base)) {
            base = Integer.toHexString(String.valueOf(customDir).hashCode());
        }
        return "custom-" + base;
    }

    @Override protected String[] getLibraries() {
        return new String[] { "SDL3", useModernDxvk() ? "main" : "main19" };
    }

    @Override protected String[] getArguments() {
        String g = getIntent() != null ? getIntent().getStringExtra("game_dir") : null;
        String u = getIntent() != null ? getIntent().getStringExtra("user_dir") : null;
        String userPath = u != null ? u : Launcher.userDir(this).getAbsolutePath();
        return new String[] {
            g != null ? g : Launcher.gameDir(this).getAbsolutePath(),
            userPath
        };
    }

    static native void nativeSetPad(int buttons, int lt, int rt, int lx, int ly, int rx, int ry);
    static native void nativeTap(float x, float y);
    static native void nativeLook(float dx, float dy);
    static native void nativeKey(int vk, boolean down);
    static native void nativeTouchLog(String line);
    static native int nativeInputContext();
    static native void nativeMouseButton(int btn, boolean down);
    static native long[] nativeBootStats();
    static native long[] nativeHudStats();
    static native String nativeHudBadge();
    static native int nativeRumbleAmplitude();
    static native void nativeRumbleInit(int present, int amplitude, int sdk);

    /* ---- sottr-rumble-v1: gamepad motors -> phone vibrator ------------
     * Ported from ROTTR rumble-v3. Native keeps only atomic motor state
     * (xinput.c, XInput + WGI); this activity owns the Vibrator. A 25 ms
     * main-looper poll (one JNI call, atomic loads, and the guest thread
     * never attaches to the JVM or blocks on a binder call) turns it into
     * vibration:
     *  - bounded 200 ms one-shots renewed at 100 ms while the motors stay
     *    nonzero, so if this poller or the process stops the effect ends
     *    within the one-shot, and renewal lands before the effect ends;
     *  - re-issued early only when the amplitude moves by 8/255 or more,
     *    so a game calling XInputSetState every frame with a slow ramp
     *    does not restart the actuator every frame (smaller moves are
     *    picked up at the next renewal);
     *  - zero motors cancel on the next poll (<=25 ms); pause, focus loss
     *    and destroy cancel synchronously, and nothing vibrates while
     *    backgrounded or unfocused even if the game left motors nonzero.
     * Heavy-only (user 2026-12-15: strong/deadly/dangerous actions only,
     * small and simple places must not rumble): native ignores raw
     * amplitude below 128 completely, no floor/boost, and rescales only
     * the passed 128..255 -> 80..255; counters/maxima in runtime.log.
     * Zero/below-threshold cancels on the next 25 ms poll, so duration
     * follows the game. Game activity only: no launcher, menu-UI or
     * touch-button haptics of our own. As in ROTTR the target is always
     * the phone; a physical pad's own motors are not driven.
     * No amplitude control: same on/off behaviour at DEFAULT_AMPLITUDE.
     * No vibrator or any failure: logged once, rumble off, never a crash. */
    private static final long RUMBLE_POLL_MS = 25;
    private static final long RUMBLE_ONESHOT_MS = 200;
    private static final long RUMBLE_RENEW_MS = 100;
    private static final int RUMBLE_REISSUE_DELTA = 8;
    private Vibrator vibrator;
    private boolean rumbleAmplitude;
    private boolean rumbleResumed;
    private boolean rumbleFocused = true;
    private boolean rumbleErrorLogged;
    private boolean rumbleFirstLogged;
    private int rumbleCurrent;          // amplitude now playing, 0 = off
    private long rumbleIssuedMs;
    private final Handler rumbleHandler = new Handler(Looper.getMainLooper());
    private final Runnable rumblePoll = new Runnable() {
        @Override public void run() {
            rumbleTick();
            if (rumbleResumed) rumbleHandler.postDelayed(this, RUMBLE_POLL_MS);
        }
    };

    private void initRumble() {
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) getSystemService(VIBRATOR_MANAGER_SERVICE);
                vibrator = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vibrator = (Vibrator) getSystemService(VIBRATOR_SERVICE);
            }
            if (vibrator != null && !vibrator.hasVibrator()) vibrator = null;
            rumbleAmplitude = vibrator != null && vibrator.hasAmplitudeControl();
        } catch (Throwable t) {
            vibrator = null;
            Log.w("SOTTRRecomp", "[rumble] sottr-rumble-v1 vibrator lookup failed: " + t);
        }
        Log.i("SOTTRRecomp", "[rumble] sottr-rumble-v1 vibrator=" + (vibrator != null ? 1 : 0)
                + " amplitude-control=" + (rumbleAmplitude ? 1 : 0)
                + " heavy-only threshold=128");
        try {
            nativeRumbleInit(vibrator != null ? 1 : 0, rumbleAmplitude ? 1 : 0,
                    Build.VERSION.SDK_INT);
        } catch (Throwable t) {
            Log.w("SOTTRRecomp", "[rumble] sottr-rumble-v1 native init failed: " + t);
        }
    }

    private void stopRumble() {
        rumbleCurrent = 0;
        if (vibrator == null) return;
        try { vibrator.cancel(); } catch (Throwable ignored) { }
    }

    private void rumbleTick() {
        if (vibrator == null) return;
        if (!rumbleResumed || !rumbleFocused) {
            if (rumbleCurrent != 0) stopRumble();
            return;
        }
        int amp;
        try {
            amp = nativeRumbleAmplitude();
        } catch (Throwable t) {
            if (!rumbleErrorLogged) {
                rumbleErrorLogged = true;
                Log.w("SOTTRRecomp", "[rumble] sottr-rumble-v1 native poll failed, rumble off: " + t);
            }
            stopRumble();
            vibrator = null;
            return;
        }
        if (amp < 0) amp = 0;
        if (amp > 255) amp = 255;
        int nativeAmp = amp;
        // Native already applied heavy-only threshold/scale; on/off
        // actuators keep one level so a ramp cannot churn re-issues.
        if (amp > 0 && !rumbleAmplitude) amp = 255;
        if (nativeAmp > 0 && !rumbleFirstLogged) {
            rumbleFirstLogged = true;
            Log.i("SOTTRRecomp", "[rumble] sottr-rumble-v1 first nonzero native-amplitude="
                    + nativeAmp + " phone-amplitude=" + amp
                    + " amplitude-control=" + (rumbleAmplitude ? 1 : 0)
                    + " (raw motors in runtime.log first nonzero line)");
        }
        if (amp == 0) {
            if (rumbleCurrent != 0) stopRumble();
            return;
        }
        long now = SystemClock.uptimeMillis();
        if (rumbleCurrent != 0
                && Math.abs(amp - rumbleCurrent) < RUMBLE_REISSUE_DELTA
                && now - rumbleIssuedMs < RUMBLE_RENEW_MS) return;
        try {
            vibrator.vibrate(VibrationEffect.createOneShot(RUMBLE_ONESHOT_MS,
                    rumbleAmplitude ? amp : VibrationEffect.DEFAULT_AMPLITUDE));
            rumbleCurrent = amp;
            rumbleIssuedMs = now;
        } catch (Throwable t) {
            if (!rumbleErrorLogged) {
                rumbleErrorLogged = true;
                Log.w("SOTTRRecomp", "[rumble] sottr-rumble-v1 vibrate failed, rumble off: " + t);
            }
            stopRumble();
            vibrator = null;
        }
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (mSurface == null) return;
        initRumble();   // sottr-rumble-v1; polling starts in onResume
        android.content.Intent in = getIntent();
        SharedPreferences prefs = getSharedPreferences(Launcher.PREFS, MODE_PRIVATE);
        // sottr-native-touch-v1: intent extra wins, else the saved
        // layout; absent/invalid is Native (old Auto/On/Off never read).
        touchLayout = (in != null && in.hasExtra(Launcher.PREF_TOUCH_LAYOUT))
                ? Launcher.normalizeTouchLayout(in.getStringExtra(Launcher.PREF_TOUCH_LAYOUT))
                : Launcher.touchLayout(prefs);
        padPopup = (in != null && in.hasExtra("pad_popup")) ? in.getBooleanExtra("pad_popup", true)
                : prefs.getBoolean(Launcher.PREF_PAD_POPUP, true);
        if (mLayout != null) {
            View touchView;
            if (Launcher.TOUCH_LAYOUT_CLASSIC.equals(touchLayout)) {
                PadView classic = new PadView(this, 1f);
                padView = classic;
                touchView = classic;
            } else {
                NativePadView nativePad = new NativePadView(this);
                padView = nativePad;
                touchView = nativePad;
            }
            touchLog("[touch] " + NativePadView.MARKER + " layout=" + touchLayout
                    + " state=" + padView.stateName());
            mLayout.addView(touchView,
                    new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            /* Non-blocking first-boot JIT compilation indicator; hides automatically on first Vulkan Present */
            bootOverlay = new LinearLayout(this);
            bootOverlay.setOrientation(LinearLayout.HORIZONTAL);
            bootOverlay.setGravity(Gravity.CENTER_VERTICAL);
            bootOverlay.setClickable(false);
            bootOverlay.setFocusable(false);
            int padH = Math.round(18 * getResources().getDisplayMetrics().density);
            int padV = Math.round(12 * getResources().getDisplayMetrics().density);
            bootOverlay.setPadding(padH, padV, padH, padV);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.argb(205, 14, 16, 22));
            bg.setCornerRadius(14 * getResources().getDisplayMetrics().density);
            bg.setStroke(2, Color.argb(120, 218, 56, 58));
            bootOverlay.setBackground(bg);

            ProgressBar spinner = new ProgressBar(this);
            int spSize = Math.round(28 * getResources().getDisplayMetrics().density);
            LinearLayout.LayoutParams spLp = new LinearLayout.LayoutParams(spSize, spSize);
            spLp.rightMargin = Math.round(14 * getResources().getDisplayMetrics().density);
            bootOverlay.addView(spinner, spLp);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            bootTitleView = new TextView(this);
            bootTitleView.setText(R.string.boot_jit_title);
            bootTitleView.setTextColor(Color.WHITE);
            bootTitleView.setTextSize(14f);
            bootSubView = new TextView(this);
            bootSubView.setText(R.string.boot_jit_init);
            bootSubView.setTextColor(Color.argb(210, 200, 205, 215));
            bootSubView.setTextSize(12f);
            col.addView(bootTitleView);
            col.addView(bootSubView);
            bootOverlay.addView(col);

            RelativeLayout.LayoutParams olp = new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            olp.addRule(RelativeLayout.CENTER_IN_PARENT);
            mLayout.addView(bootOverlay, olp);
            bootHandler.postDelayed(bootPoll, 500);

            /* Small top-right HUD pill: FPS / CPU / GPU / battery temp only
             * (default on, launcher toggle; tap = FPS-only, long-press = hide).
             * Right margin clears the PadView "Pad" toggle in the corner. */
            boolean hudOn = (in != null && in.hasExtra("hud_on")) ? in.getBooleanExtra("hud_on", true)
                    : prefs.getBoolean(Launcher.PREF_HUD, true);
            if (hudOn) {
                hudView = new HudView(this);
                RelativeLayout.LayoutParams hlp = new RelativeLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                hlp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
                hlp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT);
                hlp.topMargin = Math.round(4 * getResources().getDisplayMetrics().density);
                hlp.rightMargin = Math.round(72 * getResources().getDisplayMetrics().density);
                mLayout.addView(hudView, hlp);
                hudView.start();
            }

            /* Gamepad name popup: top-right, under the HUD pill, auto-hides. */
            float dens = getResources().getDisplayMetrics().density;
            padPopupView = new TextView(this);
            padPopupView.setTextColor(Color.rgb(243, 236, 222));
            padPopupView.setTextSize(13f);
            padPopupView.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            padPopupView.setPadding(Math.round(14 * dens), Math.round(7 * dens),
                    Math.round(14 * dens), Math.round(7 * dens));
            GradientDrawable popBg = new GradientDrawable();
            popBg.setColor(Color.argb(205, 14, 16, 12));
            popBg.setCornerRadius(20 * dens);
            popBg.setStroke(Math.max(1, Math.round(dens)), Color.argb(180, 232, 178, 84));
            padPopupView.setBackground(popBg);
            padPopupView.setVisibility(View.GONE);
            padPopupView.setClickable(false);
            padPopupView.setFocusable(false);
            RelativeLayout.LayoutParams plp = new RelativeLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            plp.addRule(RelativeLayout.ALIGN_PARENT_TOP);
            plp.addRule(RelativeLayout.ALIGN_PARENT_RIGHT);
            plp.topMargin = Math.round(40 * dens);
            plp.rightMargin = Math.round(12 * dens);
            mLayout.addView(padPopupView, plp);

            /* Live gamepad connect/disconnect + initial connected name. */
            inputManager = (InputManager) getSystemService(INPUT_SERVICE);
            if (inputManager != null) inputManager.registerInputDeviceListener(gamepadListener, padHandler);
            for (InputDevice d : PadView.realGamepads()) {
                String name = PadView.gamepadName(d);
                if (name == null) name = getString(R.string.gamepad_generic);
                knownPads.put(d.getId(), name);
            }
            if (!knownPads.isEmpty()) {
                String first = knownPads.values().iterator().next();
                padHandler.postDelayed(() -> showPadPopup(getString(R.string.gamepad_connected, first)), 900);
            }
            refreshTouchVisibility("startup");
            padHandler.postDelayed(touchStartupConfirm, 2500);
        }

        /* saves=private-v1: app-private filesDir/saves (data/data), never
         * Android/media FUSE. Always the private dir, even if an old
         * intent extra says otherwise; migration must be finished first. */
        Launcher.migrateSavesToPrivate(this);
        String saveDir = Launcher.saveDir(this).getAbsolutePath();
        nativeSetenv("W64_SAVEDIR", saveDir);

        /* Graphics preset & FPS cap */
        String preset = (in != null && in.hasExtra("gfx_preset")) ? in.getStringExtra("gfx_preset") : prefs.getString(Launcher.PREF_PRESET, "balanced");
        int fpsCap = (in != null && in.hasExtra("fps_cap")) ? in.getIntExtra("fps_cap", 60) : prefs.getInt(Launcher.PREF_FPS, 60);
        nativeSetenv("W64_GFX_PRESET", preset);
        nativeSetenv("W64_FPS_CAP", String.valueOf(fpsCap));
        /* Split perf switches: each feature its own env, unset inherits legacy master. */
        boolean perfAsync = perfExtra(in, prefs, "perf_async", Launcher.PREF_PERF_ASYNC);
        boolean perfAffinity = perfExtra(in, prefs, "perf_affinity", Launcher.PREF_PERF_AFFINITY);
        boolean perfLatency = perfExtra(in, prefs, "perf_latency", Launcher.PREF_PERF_LATENCY);
        boolean perfCache = perfExtra(in, prefs, "perf_cache", Launcher.PREF_PERF_CACHE);
        boolean perfLight = perfExtra(in, prefs, "perf_light", Launcher.PREF_PERF_LIGHT);
        nativeSetenv("W64_PERF_ASYNC", perfAsync ? "1" : "0");
        nativeSetenv("W64_PERF_AFFINITY", perfAffinity ? "1" : "0");
        nativeSetenv("W64_PERF_LATENCY", perfLatency ? "1" : "0");
        nativeSetenv("W64_PERF_CACHE", perfCache ? "1" : "0");
        nativeSetenv("W64_PERF_LIGHT", perfLight ? "1" : "0");
        /* Graphics compression switches: each its own env, native forces the
         * matching game registry value at launch (see sottr_apply_gfx_switches). */
        nativeSetenv("W64_GFX_SCALE", String.valueOf(
                (in != null && in.hasExtra("gfx_scale")) ? in.getIntExtra("gfx_scale", 100)
                        : prefs.getInt(Launcher.PREF_GFX_SCALE, 100)));
        String[][] gfxSwitches = {
            {"gfx_tex_low", Launcher.PREF_GFX_TEX_LOW, "W64_GFX_TEX_LOW"},
            {"gfx_shadow_low", Launcher.PREF_GFX_SHADOW_LOW, "W64_GFX_SHADOW_LOW"},
            {"gfx_contact_off", Launcher.PREF_GFX_CONTACT_OFF, "W64_GFX_CONTACT_OFF"},
            {"gfx_ao_off", Launcher.PREF_GFX_AO_OFF, "W64_GFX_AO_OFF"},
            {"gfx_aa_smaa", Launcher.PREF_GFX_AA_SMAA, "W64_GFX_AA_SMAA"},
            {"gfx_aniso_tri", Launcher.PREF_GFX_ANISO_TRI, "W64_GFX_ANISO_TRI"},
            {"gfx_cas", Launcher.PREF_GFX_CAS, "W64_GFX_CAS"},
            {"gfx_vol_off", Launcher.PREF_GFX_VOL_OFF, "W64_GFX_VOL_OFF"},
            {"gfx_tess_off", Launcher.PREF_GFX_TESS_OFF, "W64_GFX_TESS_OFF"},
            {"gfx_ssr_off", Launcher.PREF_GFX_SSR_OFF, "W64_GFX_SSR_OFF"},
            {"gfx_lod_low", Launcher.PREF_GFX_LOD_LOW, "W64_GFX_LOD_LOW"},
        };
        for (String[] g : gfxSwitches) {
            boolean on = (in != null && in.hasExtra(g[0]))
                    ? in.getBooleanExtra(g[0], true) : Launcher.gfxPref(prefs, g[1]);
            nativeSetenv(g[2], on ? "1" : "0");
        }
        /* ZeroFG frame generation multiplier (0=off, 2/3/4); native presenter
         * hook in gfx/dxvk/zerofg_presenter.cpp, default off. */
        nativeSetenv("SOTTR_ZEROFG", String.valueOf(
                (in != null && in.hasExtra("zerofg")) ? in.getIntExtra("zerofg", 0)
                        : prefs.getInt(Launcher.PREF_ZEROFG, 0)));
        nativeSetenv("W64_PERF_TWEAKS",
                (perfAsync || perfAffinity || perfLatency || perfCache || perfLight) ? "1" : "0");
        android.view.WindowManager.LayoutParams lp = getWindow().getAttributes();
        /* Most 120 Hz OLED panels reject 30 Hz and fall back to 120 Hz; request 60 Hz (exact 2x divider) for 30 FPS. */
        lp.preferredRefreshRate = (fpsCap <= 30) ? 60f : (float) fpsCap;
        getWindow().setAttributes(lp);

        /* Vulkan driver selection (Auto / Bundled Turnip / System / Custom .zip/.so) */
        File vkTmp = new File(getCacheDir(), "adrenotools");
        vkTmp.mkdirs();
        nativeSetenv("SOTTR_VK_TEMP_DIR", vkTmp.getAbsolutePath());
        File mesaCache = new File(getCacheDir(), "mesa_cache");
        mesaCache.mkdirs();
        nativeSetenv("SOTTR_MESA_CACHE_DIR", mesaCache.getAbsolutePath());
        /* dual-dxvk-v2: the candidate useModernDxvk() resolved and
         * preflighted before the libraries loaded, reused verbatim --
         * the env can never name a different driver than the one that
         * was checked. A rejected import is still "custom" here: the
         * imported driver loads, on the 1.9 library. The preflight line
         * itself goes to native code now that a library is loaded, for
         * runtime.log and last_diag.txt. */
        useModernDxvk();
        nativeSetenv("SOTTR_DXVK_PREFLIGHT", dxvkPreflightLine);
        VulkanDriverManager.CustomDriver custom = resolveCustomCandidate();
        String customDir = custom != null ? custom.dirPath : null;
        if (custom != null) {
            nativeSetenv("SOTTR_VK_DRIVER", "custom");
            nativeSetenv("SOTTR_VK_DRIVER_DIR", custom.dirPath);
            nativeSetenv("SOTTR_VK_DRIVER_LIB", custom.libName);
            nativeSetenv("SOTTR_VK_DRIVER_NAME", custom.name);
        } else if (intentVkMode != null) {
            // A stale "custom:<deleted>" is not a native mode; it means Auto
            // (the launcher label already reads Auto for it). System /
            // bundled Turnip / Auto pass through exactly as before.
            nativeSetenv("SOTTR_VK_DRIVER", intentVkMode.startsWith("custom:") ? "auto" : intentVkMode);
        } else {
            String saved = prefs.getString(VulkanDriverManager.PREF_DRIVER_MODE, "auto");
            nativeSetenv("SOTTR_VK_DRIVER", saved.startsWith("custom:") ? "auto" : saved);
        }
        /* dual-dxvk-v2: final modern backend only (a preflight
         * fallback sets no modern cache env at all). 3.2.1 has no
         * DXVK_STATE_CACHE_PATH; its shader cache is DXVK_SHADER_CACHE_PATH,
         * pointed at a versioned per-import namespace under user/dxvk_cache/
         * (already counted and wiped by Clear Cache), so the 1.9 state /
         * pipeline caches are never read or poisoned and a System launch
         * still finds them untouched. First modern launch therefore
         * recompiles shaders/pipelines. The 1.9 branch sets nothing here:
         * native keeps DXVK_STATE_CACHE_PATH at the user dir and Mesa keeps
         * the cache dir above, exactly as released. */
        if (useModernDxvk()) {
            String userExtra = in != null ? in.getStringExtra("user_dir") : null;
            File user = userExtra != null ? new File(userExtra) : Launcher.userDir(this);
            File dxvkCache = new File(new File(new File(user, "dxvk_cache"),
                    modernCacheKey(customDir)), "dxvk321");
            dxvkCache.mkdirs();
            nativeSetenv("DXVK_SHADER_CACHE_PATH", dxvkCache.getAbsolutePath());
            Log.i("SOTTRRecomp", "[driver] dual-dxvk-v2 backend=dxvk-3.2.1 shader-cache="
                    + dxvkCache.getAbsolutePath());
        }

        /* Internal render resolution scaling (preserving exact device aspect ratio) */
        String resMode = (in != null && in.hasExtra("res_mode")) ? in.getStringExtra("res_mode") : prefs.getString(Launcher.PREF_RES, "720");
        if (!"native".equals(resMode)) {
            int maxW = "540".equals(resMode) ? 960 : "900".equals(resMode) ? 1600 : "1080".equals(resMode) ? 1920 : 1280;
            DisplayMetrics dm = new DisplayMetrics();
            getWindowManager().getDefaultDisplay().getRealMetrics(dm);
            int w = Math.max(dm.widthPixels, dm.heightPixels), h = Math.min(dm.widthPixels, dm.heightPixels);
            if (w > maxW) {
                int sw = maxW, sh = Math.round((float) h * maxW / w / 16f) * 16;
                mSurface.setLayoutParams(new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                mSurface.getHolder().setFixedSize(sw, sh);
                nativeSetenv("W64_RENDER_SIZE", sw + "x" + sh);
            }
        }
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int kc = event.getKeyCode();
        if (kc == KeyEvent.KEYCODE_BACK) {
            if (event.getAction() == KeyEvent.ACTION_DOWN) nativeKey(0x1B /* VK_ESCAPE */, true);
            else if (event.getAction() == KeyEvent.ACTION_UP) nativeKey(0x1B /* VK_ESCAPE */, false);
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @Override public boolean dispatchGenericMotionEvent(MotionEvent event) {
        return super.dispatchGenericMotionEvent(event);
    }

    @Override protected void onDestroy() {
        bootHandler.removeCallbacks(bootPoll);
        rumbleResumed = false;             // sottr-rumble-v1
        rumbleHandler.removeCallbacks(rumblePoll);
        stopRumble();
        padHandler.removeCallbacks(hidePadPopup);
        padHandler.removeCallbacks(touchStartupConfirm);
        if (inputManager != null) inputManager.unregisterInputDeviceListener(gamepadListener);
        if (hudView != null) hudView.stop();
        super.onDestroy();
        /* Clean native process teardown so relaunch never hits SDL single-window state */
        Process.killProcess(Process.myPid());
    }
}
