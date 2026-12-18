package com.rikumi.colorosmod.hooks;

import static com.rikumi.colorosmod.XposedInit.log;
import static com.rikumi.colorosmod.XposedInit.readBoolCached;

import com.rikumi.colorosmod.xposed.XC_MethodHook;
import com.rikumi.colorosmod.xposed.XposedBridge;
import com.rikumi.colorosmod.xposed.XposedHelpers;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Disables Android 14-17 / ColorOS headphone safe media volume warnings and
 * automatic volume capping inside {@code system_server}.
 *
 * <p>Hooks {@code SoundDoseHelper}, {@code AudioServiceExtImpl}, and
 * {@code AudioService$VolumeController}, gated at runtime by {@link #KEY}.
 * Supports live toggling without rebooting {@code system_server} as well as
 * ColorOS Mod hot reload.
 */
public final class SafeVolumeHooks {
    public static final String KEY = "disable_safe_volume_warning_enabled";

    private static final String CLASS_SOUND_DOSE_HELPER = "com.android.server.audio.SoundDoseHelper";
    private static final String CLASS_AUDIO_SERVICE_EXT = "com.android.server.audio.AudioServiceExtImpl";
    private static final String CLASS_VOLUME_CONTROLLER = "com.android.server.audio.AudioService$VolumeController";

    private static final int FALLBACK_SAFE_MEDIA_VOLUME_DISABLED = 1;

    private static final Object LOCK = new Object();
    private static final Set<Object> trackedHelpers =
            Collections.newSetFromMap(new WeakHashMap<>());

    private static volatile boolean hooksInstalled;
    private static volatile Boolean lastEnabled;

    private SafeVolumeHooks() {}

    public static synchronized void hook(ClassLoader loader) {
        if (loader == null || hooksInstalled) return;

        int hooked = 0;
        hooked += hookSoundDoseHelper(loader);
        hooked += hookOplusAudioServiceExt(loader);
        hooked += hookVolumeController(loader);

        hooksInstalled = hooked > 0;
        if (hooksInstalled) {
            discoverLiveSoundDoseHelper();
            log("HOOK OK SafeVolumeHooks (" + hooked + " methods/ctors)");
        } else {
            log("HOOK FAIL SafeVolumeHooks: no target audio methods found");
        }
    }

    public static void onSettingsChanged() {
        boolean enabled = isEnabled();
        Boolean previous = lastEnabled;
        if (previous != null && previous == enabled) return;
        lastEnabled = enabled;
        if (previous == null && !enabled) return;

        discoverLiveSoundDoseHelper();
        List<Object> snapshot = snapshotHelpers();
        for (Object helper : snapshot) {
            if (enabled) {
                forceSafeMediaDisabled(helper);
            } else if (previous != null && previous) {
                restoreSafeMediaState(helper);
            }
        }
    }

    public static Object captureHotReloadHosts() {
        discoverLiveSoundDoseHelper();
        return snapshotHelpers();
    }

    public static void restoreHotReloadHosts(Object state) {
        if (state instanceof List<?> list) {
            synchronized (LOCK) {
                for (Object item : list) {
                    if (item != null) trackedHelpers.add(item);
                }
            }
        }
        onSettingsChanged();
    }

    public static void cleanupForHotReload() {
        synchronized (LOCK) {
            trackedHelpers.clear();
        }
        hooksInstalled = false;
        lastEnabled = null;
    }

    private static boolean isEnabled() {
        return readBoolCached(KEY, false);
    }

    private static void trackHelper(Object helper) {
        if (helper == null) return;
        synchronized (LOCK) {
            trackedHelpers.add(helper);
        }
    }

    private static List<Object> snapshotHelpers() {
        synchronized (LOCK) {
            return new ArrayList<>(trackedHelpers);
        }
    }

    private static void discoverLiveSoundDoseHelper() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object audioService = XposedHelpers.callStaticMethod(sm, "getService", "audio");
            if (audioService == null) return;
            Object helper = XposedHelpers.getObjectField(audioService, "mSoundDoseHelper");
            if (helper != null) trackHelper(helper);
        } catch (Throwable ignored) {
        }
    }

    private static int hookSoundDoseHelper(ClassLoader loader) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLASS_SOUND_DOSE_HELPER, loader);
        if (cls == null) {
            log("SafeVolumeHooks: class not found: " + CLASS_SOUND_DOSE_HELPER);
            return 0;
        }

        int count = 0;

        XC_MethodHook trackAndDisableAfter = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                trackHelper(param.thisObject);
                if (isEnabled()) {
                    forceSafeMediaDisabled(param.thisObject);
                }
            }
        };

        count += safeHookAllConstructors(cls, trackAndDisableAfter);
        count += safeHookAllMethods(cls, "configureSafeMedia", trackAndDisableAfter);
        count += safeHookAllMethods(cls, "onConfigureSafeMedia", trackAndDisableAfter);
        count += safeHookAllMethods(cls, "updateSafeMediaVolume_l", trackAndDisableAfter);

        // On Android 14-17, checkSafeMediaVolume / checkSafeMediaVolume_l return true when
        // the requested volume EXCEEDS the safe threshold (block/clamp/warn), and false when
        // the volume is allowed.
        XC_MethodHook returnFalseAndDisable = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                trackHelper(param.thisObject);
                if (!isEnabled()) return;
                forceSafeMediaDisabled(param.thisObject);
                param.setResult(Boolean.FALSE);
            }
        };

        count += safeHookAllMethods(cls, "checkSafeMediaVolume", returnFalseAndDisable);
        count += safeHookAllMethods(cls, "checkSafeMediaVolume_l", returnFalseAndDisable);
        count += safeHookAllMethods(cls, "raiseVolumeDisplaySafeMediaVolume", returnFalseAndDisable);

        XC_MethodHook returnFalse = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                trackHelper(param.thisObject);
                if (!isEnabled()) return;
                param.setResult(Boolean.FALSE);
            }
        };
        count += safeHookAllMethods(cls, "willDisplayWarningAfterCheckVolume", returnFalse);

        count += safeHookAllMethods(cls, "setSafeMediaVolumeEnabled", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                trackHelper(param.thisObject);
                if (!isEnabled()) return;
                if (param.args.length > 0 && Boolean.TRUE.equals(param.args[0])) {
                    param.args[0] = Boolean.FALSE;
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (isEnabled()) {
                    forceSafeMediaDisabled(param.thisObject);
                }
            }
        });

        XC_MethodHook skipAndDisable = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                trackHelper(param.thisObject);
                if (!isEnabled()) return;
                forceSafeMediaDisabled(param.thisObject);
                param.setResult(null);
            }
        };
        count += safeHookAllMethods(cls, "enforceSafeMediaVolume", skipAndDisable);
        count += safeHookAllMethods(cls, "enforceSafeMediaVolumeIfActive", skipAndDisable);

        XC_MethodHook skipOnly = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                trackHelper(param.thisObject);
                if (!isEnabled()) return;
                param.setResult(null);
            }
        };
        count += safeHookAllMethods(cls, "onCheckMusicActive", skipOnly);
        count += safeHookAllMethods(cls, "scheduleMusicActiveCheck", skipOnly);

        return count;
    }

    private static int hookOplusAudioServiceExt(ClassLoader loader) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLASS_AUDIO_SERVICE_EXT, loader);
        if (cls == null) return 0;

        return safeHookAllMethods(cls, "isNoNeedShowSafeVolumeDiag", new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (isEnabled()) {
                    param.setResult(Boolean.TRUE);
                }
            }
        });
    }

    private static int hookVolumeController(ClassLoader loader) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLASS_VOLUME_CONTROLLER, loader);
        if (cls == null) return 0;

        XC_MethodHook skipWarning = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (isEnabled()) {
                    param.setResult(null);
                }
            }
        };

        int count = 0;
        count += safeHookAllMethods(cls, "postDisplaySafeVolumeWarning", skipWarning);
        count += safeHookAllMethods(cls, "postDisplayCsdWarning", skipWarning);
        return count;
    }

    private static int safeHookAllConstructors(Class<?> cls, XC_MethodHook callback) {
        try {
            return XposedBridge.hookAllConstructors(cls, callback).size();
        } catch (Throwable t) {
            log("SafeVolumeHooks failed hooking ctors of " + cls.getName() + ": " + t);
            return 0;
        }
    }

    private static int safeHookAllMethods(Class<?> cls, String name, XC_MethodHook callback) {
        try {
            return XposedBridge.hookAllMethods(cls, name, callback).size();
        } catch (Throwable t) {
            log("SafeVolumeHooks failed hooking " + cls.getName() + "#" + name + ": " + t);
            return 0;
        }
    }

    private static void forceSafeMediaDisabled(Object soundDoseHelper) {
        if (soundDoseHelper == null) return;
        try {
            int disabledVal = FALLBACK_SAFE_MEDIA_VOLUME_DISABLED;
            try {
                Object val = XposedHelpers.getStaticObjectField(
                        soundDoseHelper.getClass(), "SAFE_MEDIA_VOLUME_DISABLED");
                if (val instanceof Number number) {
                    disabledVal = number.intValue();
                }
            } catch (Throwable ignored) {
            }

            Object lock = null;
            try {
                lock = XposedHelpers.getObjectField(soundDoseHelper, "mSafeMediaVolumeStateLock");
            } catch (Throwable ignored) {
            }

            if (lock != null) {
                synchronized (lock) {
                    XposedHelpers.setIntField(soundDoseHelper, "mSafeMediaVolumeState", disabledVal);
                    clearPendingVolumeCommand(soundDoseHelper);
                }
            } else {
                XposedHelpers.setIntField(soundDoseHelper, "mSafeMediaVolumeState", disabledVal);
                clearPendingVolumeCommand(soundDoseHelper);
            }
        } catch (Throwable t) {
            log("SafeVolumeHooks forceSafeMediaDisabled failed: " + t);
        }
    }

    private static void clearPendingVolumeCommand(Object soundDoseHelper) {
        try {
            XposedHelpers.setObjectField(soundDoseHelper, "mPendingVolumeCommand", null);
        } catch (Throwable ignored) {
        }
    }

    private static void restoreSafeMediaState(Object soundDoseHelper) {
        if (soundDoseHelper == null) return;
        try {
            Object lock = null;
            try {
                lock = XposedHelpers.getObjectField(soundDoseHelper, "mSafeMediaVolumeStateLock");
            } catch (Throwable ignored) {
            }
            if (lock != null) {
                synchronized (lock) {
                    XposedHelpers.callMethod(soundDoseHelper, "updateSafeMediaVolume_l", "ColorOSMod");
                }
            } else {
                XposedHelpers.callMethod(soundDoseHelper, "updateSafeMediaVolume_l", "ColorOSMod");
            }
            return;
        } catch (Throwable ignored) {
        }
        try {
            XposedHelpers.callMethod(soundDoseHelper, "onConfigureSafeMedia", true, "ColorOSMod");
        } catch (Throwable ignored) {
        }
    }
}
