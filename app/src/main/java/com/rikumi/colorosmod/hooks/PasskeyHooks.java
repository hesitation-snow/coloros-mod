package com.rikumi.colorosmod.hooks;

import static com.rikumi.colorosmod.XposedInit.log;
import static com.rikumi.colorosmod.XposedInit.readBoolCached;

import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.text.TextUtils;

import com.rikumi.colorosmod.XposedInit;
import com.rikumi.colorosmod.xposed.XC_MethodHook;
import com.rikumi.colorosmod.xposed.XposedBridge;
import com.rikumi.colorosmod.xposed.XposedHelpers;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Fixes third-party Passkey (Credential Manager) integration on ColorOS 14-17
 * inside {@code system_server}:
 *
 * <ol>
 *   <li>{@link #KEY_SYNC_PROVIDER}: automatically mirrors the user's selected
 *       third-party {@code autofill_service} package to
 *       {@code Settings.Secure.credential_service} and
 *       {@code credential_service_primary} whenever that package provides a
 *       {@code CredentialProviderService}, working around CN ColorOS Settings
 *       omitting those keys.</li>
 *   <li>{@link #KEY_NATIVE_SELECTOR}: suppresses
 *       {@code IntentFactory#getOemOverrideComponentName} so Android falls back
 *       to the built-in AOSP Material 3 selector
 *       ({@code com.android.credentialmanager/.CredentialSelectorActivity})
 *       instead of ColorOS's {@code com.oplus.credentialmanager} dialog.</li>
 * </ol>
 */
public final class PasskeyHooks {
    public static final String KEY_SYNC_PROVIDER = "sync_autofill_credential_provider_enabled";
    public static final String KEY_NATIVE_SELECTOR = "native_credential_selector_enabled";

    private static final String INTENT_FACTORY_CLASS =
            "android.credentials.selection.IntentFactory";
    private static final String RESULT_BUILDER_CLASS =
            "android.credentials.selection.IntentCreationResult$Builder";
    private static final String OEM_STATUS_CLASS =
            "android.credentials.selection.IntentCreationResult$OemUiUsageStatus";
    private static final String OEM_STATUS_DISABLED =
            "OEM_UI_CONFIG_SPECIFIED_FOUND_BUT_NOT_ENABLED";

    private static final String ACTION_CREDENTIAL_PROVIDER =
            "android.service.credentials.CredentialProviderService";
    private static final String PERM_BIND_CREDENTIAL_PROVIDER =
            "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE";

    private static final String SETTING_AUTOFILL_SERVICE = "autofill_service";
    private static final String SETTING_CREDENTIAL_SERVICE = "credential_service";
    private static final String SETTING_CREDENTIAL_SERVICE_PRIMARY = "credential_service_primary";

    private static final String CODEBOOK_PACKAGE = "com.coloros.codebook";
    private static final String CREDMAN_PACKAGE = "com.android.credentialmanager";

    private static final long SYNC_DEBOUNCE_MS = 300L;
    private static final int PRIMARY_USER_ID = 0;

    private static final Object LOCK = new Object();

    private static volatile boolean hooksInstalled;
    private static volatile Boolean lastSyncEnabled;

    private static HandlerThread workerThread;
    private static Handler workerHandler;
    private static ContentObserver settingsObserver;
    private static Context observerContext;
    private static final Runnable SYNC_RUNNABLE = PasskeyHooks::syncPrimaryUserSafe;

    private PasskeyHooks() {}

    public static synchronized void hook(ClassLoader loader) {
        if (loader == null || hooksInstalled) return;

        int hooked = 0;
        Class<?> intentFactory = XposedHelpers.findClassIfExists(INTENT_FACTORY_CLASS, loader);
        if (intentFactory != null) {
            try {
                // Deoptimize callers in boot-framework.oat so private static getOemOverrideComponentName
                // is never bypassed via AOT inlining inside system_server.
                for (Method m : intentFactory.getDeclaredMethods()) {
                    String name = m.getName();
                    if ("setCredentialSelectorUiComponentName".equals(name)
                            || "createCredentialSelectorIntentInternal".equals(name)) {
                        XposedBridge.deoptimize(m);
                    }
                }
                hooked = XposedBridge.hookAllMethods(
                        intentFactory,
                        "getOemOverrideComponentName",
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                if (!isNativeSelectorEnabled()) return;
                                markOemUiNotEnabled(param.args);
                                param.setResult(null);
                            }
                        }).size();
            } catch (Throwable t) {
                log("HOOK FAIL PasskeyHooks IntentFactory: " + t);
            }
        }

        hooksInstalled = true;
        log("HOOK OK PasskeyHooks (intentFactoryHooks=" + hooked + ")");
    }

    public static void onSettingsChanged() {
        boolean syncEnabled = isSyncProviderEnabled();
        Boolean previous = lastSyncEnabled;
        if (previous != null && previous == syncEnabled) return;
        lastSyncEnabled = syncEnabled;

        if (syncEnabled) {
            ensureObserverRegistered();
            scheduleSync();
        } else if (previous != null && previous) {
            unregisterObserver();
        }
    }

    public static void cleanupForHotReload() {
        unregisterObserver();
        synchronized (LOCK) {
            if (workerHandler != null) {
                workerHandler.removeCallbacks(SYNC_RUNNABLE);
                workerHandler = null;
            }
            if (workerThread != null) {
                try {
                    workerThread.quitSafely();
                } catch (Throwable ignored) {
                }
                workerThread = null;
            }
            hooksInstalled = false;
            lastSyncEnabled = null;
        }
    }

    private static boolean isSyncProviderEnabled() {
        return readBoolCached(KEY_SYNC_PROVIDER, false);
    }

    private static boolean isNativeSelectorEnabled() {
        return readBoolCached(KEY_NATIVE_SELECTOR, false);
    }

    private static void markOemUiNotEnabled(Object[] args) {
        if (args == null) return;
        for (Object arg : args) {
            if (arg == null || !RESULT_BUILDER_CLASS.equals(arg.getClass().getName())) continue;
            try {
                Class<?> statusClass = XposedHelpers.findClassIfExists(
                        OEM_STATUS_CLASS, arg.getClass().getClassLoader());
                if (statusClass == null) return;
                Object status = XposedHelpers.getStaticObjectField(statusClass, OEM_STATUS_DISABLED);
                if (status != null) {
                    XposedHelpers.callMethod(arg, "setOemUiUsageStatus", status);
                }
            } catch (Throwable ignored) {
            }
            return;
        }
    }

    private static Handler ensureWorkerHandler() {
        synchronized (LOCK) {
            if (workerHandler == null) {
                workerThread = new HandlerThread("ColorOSMod-PasskeySync");
                workerThread.start();
                workerHandler = new Handler(workerThread.getLooper());
            }
            return workerHandler;
        }
    }

    private static void scheduleSync() {
        try {
            Handler handler = ensureWorkerHandler();
            handler.removeCallbacks(SYNC_RUNNABLE);
            handler.postDelayed(SYNC_RUNNABLE, SYNC_DEBOUNCE_MS);
        } catch (Throwable t) {
            log("PasskeyHooks scheduleSync failed: " + t);
        }
    }

    private static void ensureObserverRegistered() {
        synchronized (LOCK) {
            if (settingsObserver != null) return;
        }
        Context ctx = getSystemContext();
        if (ctx == null) return;
        ContentResolver cr = ctx.getContentResolver();
        if (cr == null) return;

        Handler handler = ensureWorkerHandler();
        ContentObserver observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                if (isSyncProviderEnabled()) {
                    scheduleSync();
                }
            }
        };

        synchronized (LOCK) {
            if (settingsObserver != null) return;
            try {
                registerSecureObserver(cr, SETTING_AUTOFILL_SERVICE, observer);
                registerSecureObserver(cr, SETTING_CREDENTIAL_SERVICE, observer);
                registerSecureObserver(cr, SETTING_CREDENTIAL_SERVICE_PRIMARY, observer);
                settingsObserver = observer;
                observerContext = ctx;
            } catch (Throwable t) {
                log("PasskeyHooks registerObserver failed: " + t);
                try {
                    cr.unregisterContentObserver(observer);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void registerSecureObserver(
            ContentResolver cr, String settingKey, ContentObserver observer) {
        Uri uri = Settings.Secure.getUriFor(settingKey);
        if (uri == null) return;
        try {
            XposedHelpers.callMethod(cr, "registerContentObserver",
                    uri, false, observer, PRIMARY_USER_ID);
        } catch (Throwable ignored) {
            cr.registerContentObserver(uri, false, observer);
        }
    }

    private static void unregisterObserver() {
        ContentObserver observer;
        Context ctx;
        synchronized (LOCK) {
            observer = settingsObserver;
            ctx = observerContext;
            settingsObserver = null;
            observerContext = null;
            if (workerHandler != null) {
                workerHandler.removeCallbacks(SYNC_RUNNABLE);
            }
        }
        if (observer != null && ctx != null) {
            try {
                ctx.getContentResolver().unregisterContentObserver(observer);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void syncPrimaryUserSafe() {
        if (!isSyncProviderEnabled()) return;
        Context ctx = getSystemContext();
        if (ctx == null) return;
        ensureObserverRegistered();

        long ident = Binder.clearCallingIdentity();
        try {
            syncProviderForUser(ctx, PRIMARY_USER_ID);
        } catch (Throwable t) {
            log("PasskeyHooks sync failed: " + t);
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static void syncProviderForUser(Context context, int userId) {
        ContentResolver cr = context.getContentResolver();
        if (cr == null) return;

        String autofill = getSecureString(cr, SETTING_AUTOFILL_SERVICE, userId);
        String pkg = extractPackageName(autofill);
        if (pkg == null || CODEBOOK_PACKAGE.equals(pkg) || CREDMAN_PACKAGE.equals(pkg)) {
            return;
        }

        String credComponent = resolveCredentialProviderComponent(context, pkg, userId);
        if (credComponent == null) return;

        String currentEnabled = getSecureString(cr, SETTING_CREDENTIAL_SERVICE, userId);
        String currentPrimary = getSecureString(cr, SETTING_CREDENTIAL_SERVICE_PRIMARY, userId);

        boolean changed = false;
        if (!containsComponent(currentEnabled, credComponent)) {
            putSecureString(cr, SETTING_CREDENTIAL_SERVICE, credComponent, userId);
            changed = true;
        }
        if (!sameComponent(currentPrimary, credComponent)) {
            putSecureString(cr, SETTING_CREDENTIAL_SERVICE_PRIMARY, credComponent, userId);
            changed = true;
        }
        if (changed) {
            log("PasskeyHooks synced credential provider for user " + userId + ": " + credComponent);
        }
    }

    static String extractPackageName(String flattenedComponent) {
        if (TextUtils.isEmpty(flattenedComponent)) return null;
        ComponentName cn = ComponentName.unflattenFromString(flattenedComponent.trim());
        if (cn == null) return null;
        String pkg = cn.getPackageName();
        return TextUtils.isEmpty(pkg) ? null : pkg;
    }

    static boolean sameComponent(String current, String target) {
        if (TextUtils.isEmpty(current) || TextUtils.isEmpty(target)) return false;
        ComponentName curCn = ComponentName.unflattenFromString(current.trim());
        ComponentName tgtCn = ComponentName.unflattenFromString(target.trim());
        return curCn != null && curCn.equals(tgtCn);
    }

    static boolean containsComponent(String colonSeparatedList, String target) {
        if (TextUtils.isEmpty(colonSeparatedList) || TextUtils.isEmpty(target)) return false;
        ComponentName tgtCn = ComponentName.unflattenFromString(target.trim());
        if (tgtCn == null) return false;
        for (String item : colonSeparatedList.split(":")) {
            if (TextUtils.isEmpty(item)) continue;
            ComponentName cn = ComponentName.unflattenFromString(item.trim());
            if (tgtCn.equals(cn)) return true;
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static String resolveCredentialProviderComponent(
            Context context, String packageName, int userId) {
        PackageManager pm = context.getPackageManager();
        if (pm == null) return null;

        Intent intent = new Intent(ACTION_CREDENTIAL_PROVIDER).setPackage(packageName);
        int flags = PackageManager.GET_META_DATA | PackageManager.MATCH_DISABLED_UNTIL_USED_COMPONENTS;
        List<ResolveInfo> results = null;
        try {
            Object raw = XposedHelpers.callMethod(pm, "queryIntentServicesAsUser",
                    intent, flags, userId);
            if (raw instanceof List<?>) {
                results = (List<ResolveInfo>) raw;
            }
        } catch (Throwable ignored) {
        }
        if (results == null && userId == PRIMARY_USER_ID) {
            try {
                results = pm.queryIntentServices(intent, flags);
            } catch (Throwable ignored) {
            }
        }
        if (results == null || results.isEmpty()) return null;

        for (ResolveInfo ri : results) {
            if (ri == null || ri.serviceInfo == null) continue;
            ServiceInfo si = ri.serviceInfo;
            if (!packageName.equals(si.packageName) || !si.enabled) continue;
            if (!PERM_BIND_CREDENTIAL_PROVIDER.equals(si.permission)) continue;
            if (TextUtils.isEmpty(si.name)) continue;
            return new ComponentName(si.packageName, si.name).flattenToString();
        }
        return null;
    }

    private static String getSecureString(ContentResolver cr, String key, int userId) {
        try {
            return (String) XposedHelpers.callStaticMethod(
                    Settings.Secure.class, "getStringForUser", cr, key, userId);
        } catch (Throwable ignored) {
            return userId == PRIMARY_USER_ID ? Settings.Secure.getString(cr, key) : null;
        }
    }

    private static void putSecureString(ContentResolver cr, String key, String value, int userId) {
        try {
            XposedHelpers.callStaticMethod(
                    Settings.Secure.class, "putStringForUser", cr, key, value, userId);
        } catch (Throwable ignored) {
            if (userId == PRIMARY_USER_ID) {
                Settings.Secure.putString(cr, key, value);
            }
        }
    }

    private static Context getSystemContext() {
        try {
            Class<?> at = XposedHelpers.findClass(
                    "android.app.ActivityThread", ClassLoader.getSystemClassLoader());
            Object thread = XposedHelpers.callStaticMethod(at, "currentActivityThread");
            if (thread != null) {
                Object sysCtx = XposedHelpers.callMethod(thread, "getSystemContext");
                if (sysCtx instanceof Context ctx) return ctx;
            }
        } catch (Throwable ignored) {
        }
        return XposedInit.currentApplication();
    }
}
