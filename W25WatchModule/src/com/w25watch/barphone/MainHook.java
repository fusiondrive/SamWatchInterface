package com.w25watch.barphone;

import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    // W25 cover screen policy: COVER=has cover, WATCHFACE=watchface support, AOD=AOD on cover,
    // LOCKSCREEN=lock screen on cover, LARGESCREEN=large cover (W-series specific)
    private static final String SUBDISPLAY_POLICY =
            "COVER|WATCHFACE|AOD|LOCKSCREEN|LARGESCREEN";
    private static final String TAG = "W25WatchHook";
    private static final String WATCH_STYLE_SYSTEM_KEY = "premium_watch_style_option";
    private static final String WATCH_STYLE_PREFS = "w25_watch_compat";
    private static final String WATCH_STYLE_PREF_KEY = "watch_style";
    private static volatile Context premiumWatchContext;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        String pkg = lpparam.packageName;
        if ("com.android.systemui".equals(pkg)
                || "com.sec.android.app.premiumwatch".equals(pkg)
                || "com.samsung.android.app.aodservice".equals(pkg)) {
            Log.i(TAG, "loaded in " + pkg);
        }
        if ("com.android.systemui".equals(pkg)) {
            hookSystemUIForPremiumWatchLaunch(lpparam.classLoader);
        } else if ("com.sec.android.app.premiumwatch".equals(pkg)) {
            capturePremiumWatchContext(lpparam.classLoader);
            hookWindowManager(lpparam.classLoader);
            hookPremiumWatchWindowType(lpparam.classLoader);
            hookPremiumWatchSleep(lpparam.classLoader);
            hookPremiumWatchStyleSetting(lpparam.classLoader);
        } else if ("com.samsung.android.app.aodservice".equals(pkg)) {
            // Must hook SemFloatingFeature before forcing AbstractC0974St0 to load,
            // so its static init reads our W25 subdisplay policy instead of the real one.
            hookFloatingFeature(lpparam.classLoader);
            hookWindowManager(lpparam.classLoader);
            hookAbstractFlagsB(lpparam.classLoader);
        }
    }

    // -------------------------------------------------------------------------
    // Hook 1: SemFloatingFeature -- makes AbstractC0974St0.D/E/G/I/J all true
    // -------------------------------------------------------------------------
    private void hookFloatingFeature(ClassLoader cl) {
        final String FF_CLASS = "com.samsung.android.feature.SemFloatingFeature";
        final String KEY = "SEC_FLOATING_FEATURE_LOCKSCREEN_CONFIG_SUBDISPLAY_POLICY";

        XC_MethodHook interceptor = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (KEY.equals(param.args[0])) {
                    param.setResult(SUBDISPLAY_POLICY);
                }
            }
        };

        try {
            XposedHelpers.findAndHookMethod(FF_CLASS, cl, "getString", String.class, interceptor);
        } catch (Throwable ignored) {}

        try {
            XposedHelpers.findAndHookMethod(FF_CLASS, cl, "getString",
                    String.class, String.class, interceptor);
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Hook 2: SemWindowManager.isFolded() -- always returns true
    // The app calls this to decide whether to show cover screen AOD.
    // PremiumWatch also calls finish() if isFolded() is false.
    // -------------------------------------------------------------------------
    private void hookWindowManager(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "com.samsung.android.view.SemWindowManager", cl, "isFolded",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.setResult(true);
                        }
                    });
        } catch (Throwable ignored) {}
    }

    // PremiumWatch normally runs as a priv-app and creates a type-2009 system
    // window. When it is installed as a data app before the next module mount,
    // that window is rejected even though draw-over-other-apps is allowed.
    // Restrict the compatibility redirect to PremiumWatch's own process.
    private void hookPremiumWatchWindowType(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "android.view.WindowManagerImpl", cl, "addView",
                    View.class, ViewGroup.LayoutParams.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args[1] instanceof WindowManager.LayoutParams) {
                                WindowManager.LayoutParams attrs =
                                        (WindowManager.LayoutParams) param.args[1];
                                if (attrs.type == 2009) {
                                    attrs.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
                                }
                            }
                        }
                    });
        } catch (Throwable ignored) {}
    }

    // The priv-app version is allowed to call semGoToSleep() after the
    // animation. Until the system module is mounted, let the activity finish
    // normally without making the privileged binder call.
    private void hookPremiumWatchSleep(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "android.os.PowerManager", cl, "semGoToSleep", long.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            param.setResult(null);
                        }
                    });
        } catch (Throwable ignored) {}
    }

    // Android 16 moves premium_watch_style_option out of Settings.System. The
    // old Samsung app still writes through Settings.System and the provider
    // rejects that migrated key. Keep the selection in PremiumWatch's private
    // SharedPreferences and redirect only this app's reads and writes. No
    // global setting, unrelated key, or other process is affected.
    private void hookPremiumWatchStyleSetting(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "android.provider.Settings$System", cl, "putInt",
                    ContentResolver.class, String.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!WATCH_STYLE_SYSTEM_KEY.equals(param.args[1])) return;
                            Context context = getPremiumWatchContext();
                            if (context == null) {
                                Log.e(TAG, "no context available for watch style write");
                                return;
                            }
                            int value = (Integer) param.args[2];
                            context.getSharedPreferences(
                                            WATCH_STYLE_PREFS, Context.MODE_PRIVATE)
                                    .edit().putInt(WATCH_STYLE_PREF_KEY, value).apply();
                            Log.i(TAG, "saved watch style " + value);
                            param.setResult(true);
                        }
                    });

            XposedHelpers.findAndHookMethod(
                    "android.provider.Settings$System", cl, "getInt",
                    ContentResolver.class, String.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!WATCH_STYLE_SYSTEM_KEY.equals(param.args[1])) return;
                            Context context = getPremiumWatchContext();
                            if (context == null) return;
                            param.setResult(getSavedWatchStyle(context));
                        }
                    });
            Log.i(TAG, "watch style Settings hooks installed");
        } catch (Throwable t) {
            Log.e(TAG, "failed to hook watch style Settings methods", t);
        }

        try {
            Class<?> preferenceClass =
                    XposedHelpers.findClass("androidx.preference.Preference", cl);
            XC_MethodHook premiumWatchListener = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object fragment =
                            XposedHelpers.getObjectField(param.thisObject, "f2297a");
                    selectAndSaveWatchStyle(fragment, 1);
                    param.setResult(true);
                }
            };
            XposedHelpers.findAndHookMethod(
                    "p0.h", cl, "onPreferenceChange",
                    preferenceClass, Object.class, premiumWatchListener);

            XC_MethodHook logoListener = new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Object fragment =
                            XposedHelpers.getObjectField(param.thisObject, "f2299a");
                    selectAndSaveWatchStyle(fragment, 0);
                    param.setResult(true);
                }
            };
            XposedHelpers.findAndHookMethod(
                    "p0.j", cl, "onPreferenceChange",
                    preferenceClass, Object.class, logoListener);
            Log.i(TAG, "watch style preference hooks installed");
        } catch (Throwable t) {
            Log.e(TAG, "failed to hook watch style preferences", t);
        }

        try {
            final Class<?> settingsClass = XposedHelpers.findClass(
                    "com.sec.android.app.premiumwatch.settings.WatchStyleSettings", cl);
            XposedHelpers.findAndHookMethod(
                    settingsClass, "c", settingsClass, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Object fragment = param.args[0];
                            int value = (Integer) param.args[1];
                            selectAndSaveWatchStyle(fragment, value);
                            // Skip the original call that writes the migrated key.
                            param.setResult(null);
                        }
                    });
            Log.i(TAG, "watch style writer hook installed");
        } catch (Throwable t) {
            Log.e(TAG, "failed to hook watch style writer", t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    "s0.f", cl, "c", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            Context context = (Context) param.args[0];
                            int value = getSavedWatchStyle(context);
                            param.setResult(value);
                        }
                    });
            Log.i(TAG, "watch style reader hook installed");
        } catch (Throwable t) {
            Log.e(TAG, "failed to hook watch style reader", t);
        }

        try {
            XposedHelpers.findAndHookMethod(
                    "com.sec.android.app.premiumwatch.settings.WatchStyleSettings",
                    cl, "onCreate", android.os.Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object fragment = param.thisObject;
                            Context context = (Context)
                                    XposedHelpers.callMethod(fragment, "getActivity");
                            int value = getSavedWatchStyle(context);
                            XposedHelpers.setIntField(fragment, "f944a", value);
                            Object premiumWatch = XposedHelpers.getObjectField(fragment, "c");
                            Object logo = XposedHelpers.getObjectField(fragment, "f945d");
                            XposedHelpers.callMethod(premiumWatch, "setChecked", value == 1);
                            XposedHelpers.callMethod(logo, "setChecked", value != 1);
                        }
                    });
            Log.i(TAG, "watch style UI hook installed");
        } catch (Throwable t) {
            Log.e(TAG, "failed to hook watch style UI", t);
        }
    }

    private void capturePremiumWatchContext(ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "android.app.Application", cl, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Context context = (Context) param.thisObject;
                            premiumWatchContext = context.getApplicationContext();
                            Log.i(TAG, "captured PremiumWatch context");
                        }
                    });
        } catch (Throwable t) {
            Log.e(TAG, "failed to capture PremiumWatch context", t);
        }
    }

    private Context getPremiumWatchContext() {
        if (premiumWatchContext != null) return premiumWatchContext;
        try {
            Class<?> activityThread =
                    XposedHelpers.findClass("android.app.ActivityThread", null);
            Context context = (Context)
                    XposedHelpers.callStaticMethod(activityThread, "currentApplication");
            if (context != null) premiumWatchContext = context.getApplicationContext();
        } catch (Throwable t) {
            Log.e(TAG, "failed to resolve PremiumWatch context", t);
        }
        return premiumWatchContext;
    }

    private void selectAndSaveWatchStyle(Object fragment, int value) {
        Context context = (Context) XposedHelpers.callMethod(fragment, "getActivity");
        Object premiumWatch = XposedHelpers.getObjectField(fragment, "c");
        Object logo = XposedHelpers.getObjectField(fragment, "f945d");
        XposedHelpers.callMethod(premiumWatch, "setChecked", value == 1);
        XposedHelpers.callMethod(logo, "setChecked", value != 1);
        XposedHelpers.setIntField(fragment, "f944a", value);
        context.getSharedPreferences(WATCH_STYLE_PREFS, Context.MODE_PRIVATE)
                .edit().putInt(WATCH_STYLE_PREF_KEY, value).apply();
        Log.i(TAG, "saved watch style " + value);
    }

    private int getSavedWatchStyle(Context context) {
        if (context == null) return 0;
        return context.getSharedPreferences(WATCH_STYLE_PREFS, Context.MODE_PRIVATE)
                .getInt(WATCH_STYLE_PREF_KEY, 0);
    }

    // -------------------------------------------------------------------------
    // Hook 4: AbstractC0974St0.B -- forces "e5 model" flag to true
    //
    // AbstractC0974St0 has a static initializer that sets boolean flags from
    // SemFloatingFeature and Build.MODEL. Flag B requires model to contain "e5"
    // (W25 series), which is never true on S24. B=false means ClockInfoManager
    // (C4854zm) never calls t(TYPE_WATCHFACE_ANALOG_PREMIUM_WATCH, ...) so the
    // premium watch clock type (100014) is never registered.
    //
    // We call findClass() here which triggers the static init (with our
    // SemFloatingFeature hook already active, so D/E/G/I/J all get set to true),
    // then immediately override B=true via reflection.
    // -------------------------------------------------------------------------
    private void hookAbstractFlagsB(ClassLoader cl) {
        try {
            // AbstractC0974St0 in device AODService v8.9.x = aod.aB0 (classes3.dex)
            // Field B = "e5" model check; must be true to register TYPE_WATCHFACE_ANALOG_PREMIUM_WATCH
            Class<?> stClass = XposedHelpers.findClass("aod.aB0", cl);
            java.lang.reflect.Field fieldB = stClass.getDeclaredField("B");
            fieldB.setAccessible(true);
            fieldB.set(null, true);
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Hook 5: Launch PremiumWatch on SCREEN_OFF (lock screen) for ~8 seconds
    //
    // On W25, folding the phone activates the cover screen immediately.
    // On a bar phone we listen for ACTION_SCREEN_OFF in SystemUI.
    // We wait for keyguard to lock with retry logic (up to 3 attempts,
    // 800 ms initial + 600 ms between retries = up to ~2 s total).
    // Session ID prevents stale retries from a previous SCREEN_OFF from
    // firing after a new one arrives.
    // PremiumWatch has setTurnScreenOn(true) so it wakes the display itself,
    // and its built-in 8-second timer calls semGoToSleep() when done.
    // -------------------------------------------------------------------------
    private void hookSystemUIForPremiumWatchLaunch(final ClassLoader cl) {
        try {
            XposedHelpers.findAndHookMethod(
                    "android.app.Application", cl, "onCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            final Context ctx = (Context) param.thisObject;
                            Log.i(TAG, "registering SCREEN_OFF receiver in SystemUI");
                            final Handler handler = new Handler(Looper.getMainLooper());
                            // Cooldown: ignore SCREEN_OFF for 30 s after each launch
                            // to prevent PremiumWatch's own semGoToSleep() from re-triggering.
                            final long[] lastLaunch = {0L};
                            final long COOLDOWN_MS = 30000L;
                            // Incremented on each SCREEN_OFF so stale retry chains abort.
                            final int[] currentSession = {0};
                            IntentFilter filter = new IntentFilter(Intent.ACTION_SCREEN_OFF);
                            ctx.registerReceiver(new BroadcastReceiver() {
                                @Override
                                public void onReceive(final Context context, Intent intent) {
                                    Log.i(TAG, "received SCREEN_OFF");
                                    final long now = android.os.SystemClock.elapsedRealtime();
                                    if (now - lastLaunch[0] < COOLDOWN_MS) {
                                        return;
                                    }
                                    final int session = ++currentSession[0];
                                    // First attempt at 800 ms; retries at +600 ms each (max 3 tries total).
                                    // Android 16 keyguard locking is slower than 500 ms in many cases.
                                    scheduleLaunchAttempt(ctx, handler, lastLaunch, session,
                                            currentSession, 800L, 3);
                                }
                            }, filter);
                        }
                    });
        } catch (Throwable error) {
            Log.e(TAG, "failed to register SystemUI receiver", error);
        }
    }

    private void scheduleLaunchAttempt(final Context ctx, final Handler handler,
            final long[] lastLaunch, final int session, final int[] currentSession,
            long delayMs, final int retriesLeft) {
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                // Abandon if a newer SCREEN_OFF arrived while we were waiting.
                if (session != currentSession[0]) return;
                try {
                    int enabled = Settings.System.getInt(
                            ctx.getContentResolver(), "premium_watch_switch_onoff", 0);
                    if (enabled != 1) return;
                    KeyguardManager km = (KeyguardManager)
                            ctx.getSystemService(Context.KEYGUARD_SERVICE);
                    if (km == null) return;
                    if (!km.isKeyguardLocked()) {
                        if (retriesLeft > 0) {
                            scheduleLaunchAttempt(ctx, handler, lastLaunch, session,
                                    currentSession, 600L, retriesLeft - 1);
                        }
                        return;
                    }
                    lastLaunch[0] = android.os.SystemClock.elapsedRealtime();
                    Log.i(TAG, "launching PremiumWatch");
                    Intent watchIntent = new Intent();
                    watchIntent.setComponent(new ComponentName(
                            "com.sec.android.app.premiumwatch",
                            "com.sec.android.app.premiumwatch.activity.PremiumWatch"));
                    watchIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                    ctx.startActivity(watchIntent);
                    // PremiumWatch's own semGoToSleep() requires DEVICE_POWER.
                    // SystemUI already has that permission, so let it put the
                    // display back to sleep after the animation has finished.
                    handler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            if (session != currentSession[0]) return;
                            try {
                                KeyguardManager currentKm = (KeyguardManager)
                                        ctx.getSystemService(Context.KEYGUARD_SERVICE);
                                if (currentKm == null || !currentKm.isKeyguardLocked()) return;
                                Object powerManager = ctx.getSystemService(Context.POWER_SERVICE);
                                XposedHelpers.callMethod(powerManager, "goToSleep",
                                        android.os.SystemClock.uptimeMillis());
                            } catch (Throwable ignored) {}
                        }
                    }, 8400L);
                } catch (Throwable ignored) {}
            }
        }, delayMs);
    }

    // -------------------------------------------------------------------------
    // Hook 3: DisplayManager.getDisplay(int) -- maps cover display ID to 0
    //
    // On foldables, cover screen has a separate display ID (EXTRA_BUILT_IN_DISPLAY).
    // On bar phones that field doesn't exist (returns -1), so getDisplay(-1) = null.
    // With G=true the app calls getDisplay(EXTRA_BUILT_IN_DISPLAY) to get the cover
    // display; we redirect any null result back to display 0.
    // -------------------------------------------------------------------------
    private void hookDisplayManager(ClassLoader cl) {
        // Use ThreadLocal to prevent re-entrant calls when we call getDisplay(0) ourselves
        final ThreadLocal<Boolean> redirecting = new ThreadLocal<Boolean>() {
            @Override
            protected Boolean initialValue() { return false; }
        };

        try {
            XposedHelpers.findAndHookMethod(
                    "android.hardware.display.DisplayManager", cl,
                    "getDisplay", int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                            if (param.getResult() == null && !redirecting.get()) {
                                redirecting.set(true);
                                try {
                                    // Return the bar phone's primary display instead
                                    Object display = XposedHelpers.callMethod(
                                            param.thisObject, "getDisplay", 0);
                                    param.setResult(display);
                                } finally {
                                    redirecting.set(false);
                                }
                            }
                        }
                    });
        } catch (Throwable ignored) {}
    }
}
