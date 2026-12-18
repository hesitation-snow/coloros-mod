package com.rikumi.colorosmod.hooks;

import static com.rikumi.colorosmod.XposedInit.log;
import static com.rikumi.colorosmod.XposedInit.readBoolCached;

import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;

import com.rikumi.colorosmod.xposed.XC_LoadPackage;
import com.rikumi.colorosmod.xposed.XC_MethodHook;
import com.rikumi.colorosmod.xposed.XposedBridge;
import com.rikumi.colorosmod.xposed.XposedHelpers;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Scopes user-configured status bar icon hiding ({@code icon_blacklist}) to the
 * status bar ({@code HOME} / {@code KEYGUARD}) only, keeping hidden icons visible
 * in the Control Center / Quick Settings header ({@code QS}).
 *
 * <p>Covers both:
 * <ul>
 *   <li>Standard and Oplus icons managed by {@code StatusBarIconControllerImpl}
 *       and {@code IconManager} (e.g. NFC, VPN, volume/mute, Bluetooth, alarm,
 *       VoLTE/VoWiFi, headset, hotspot, DND, etc.), while preserving ColorOS's
 *       per-location {@code mBlockList} and enterprise {@code mIconHidePolicyList}.</li>
 *   <li>Modern connectivity pipeline icons ({@code wifi}, {@code mobile},
 *       {@code stacked_mobile}, {@code airplane}, {@code ethernet}) by suppressing
 *       global force-hide in {@code ConnectivityRepositoryImpl} and
 *       {@code StatusBarSignalPolicy}, and applying per-container ignored slots
 *       to non-QS {@code StatusIconContainer}s instead.</li>
 * </ul>
 */
public final class StatusBarQsIconsHooks {
    public static final String KEY = "statusbar_hide_only_statusbar_enabled";

    private static final String ICON_BLACKLIST_KEY = "icon_blacklist";
    private static final String NULL_VALUE_SENTINEL = "\u0000__NULL__";

    private static final String CLASS_ICON_CONTROLLER =
            "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl";
    private static final String CLASS_ICON_MANAGER =
            "com.android.systemui.statusbar.phone.ui.IconManager";
    private static final String CLASS_CONNECTIVITY_TUNABLE =
            "com.android.systemui.statusbar.pipeline.shared.data.repository."
                    + "ConnectivityRepositoryImpl$forceHiddenSlots$1$callback$1";
    private static final String CLASS_SIGNAL_POLICY =
            "com.android.systemui.statusbar.phone.StatusBarSignalPolicy";

    private static final Handler main = new Handler(Looper.getMainLooper());

    private static final WeakHashMap<Object, Boolean> controllers = new WeakHashMap<>();
    private static final WeakHashMap<Object, String> connectivityCallbacks = new WeakHashMap<>();
    private static final WeakHashMap<Object, String> signalPolicies = new WeakHashMap<>();
    private static final WeakHashMap<ViewGroup, Set<String>> managedIgnoredSlots = new WeakHashMap<>();

    private static final ThreadLocal<Boolean> replayingConnectivity = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> replayingSignalPolicy = new ThreadLocal<>();

    private static volatile Boolean lastAppliedEnabled;

    private StatusBarQsIconsHooks() {}

    public static void hook(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.classLoader == null) return;
        ClassLoader loader = lpparam.classLoader;

        boolean iconControllerOk = hookIconController(loader);
        boolean iconManagerOk = hookIconManager(loader);
        boolean connectivityOk = hookConnectivityRepository(loader);
        boolean signalPolicyOk = hookSignalPolicy(loader);

        log("HOOK StatusBarQsIconsHooks (controller=" + iconControllerOk
                + ", manager=" + iconManagerOk
                + ", connectivity=" + connectivityOk
                + ", signalPolicy=" + signalPolicyOk + ")");
    }

    private static boolean isEnabled() {
        return readBoolCached(KEY, false);
    }

    private static boolean isQsLocation(Object location) {
        return location instanceof Enum<?> enumVal && "QS".equals(enumVal.name());
    }

    private static boolean isCarrierGroupLocation(Object location) {
        return location instanceof Enum<?> enumVal && "SHADE_CARRIER_GROUP".equals(enumVal.name());
    }

    private static void trackController(Object controller) {
        if (controller == null) return;
        synchronized (controllers) {
            controllers.put(controller, Boolean.TRUE);
        }
    }

    private static boolean hookIconController(ClassLoader loader) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLASS_ICON_CONTROLLER, loader);
        if (cls == null) {
            log("HOOK FAIL StatusBarQsIconsHooks: missing " + CLASS_ICON_CONTROLLER);
            return false;
        }
        try {
            XposedBridge.hookAllConstructors(cls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    trackController(param.thisObject);
                }
            });
            XposedBridge.hookAllMethods(cls, "addIconGroup", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    trackController(param.thisObject);
                    if (param.args.length > 0 && param.args[0] != null) {
                        syncSingleManagerIgnoredSlots(param.thisObject, param.args[0], isEnabled());
                    }
                }
            });
            XposedBridge.hookAllMethods(cls, "onTuningChanged", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    trackController(param.thisObject);
                    if (param.args.length > 0 && ICON_BLACKLIST_KEY.equals(param.args[0])) {
                        syncControllerIgnoredSlots(param.thisObject, isEnabled());
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            log("HOOK FAIL StatusBarQsIconsHooks StatusBarIconControllerImpl: " + t);
            return false;
        }
    }

    private static boolean hookIconManager(ClassLoader loader) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLASS_ICON_MANAGER, loader);
        if (cls == null) {
            log("HOOK FAIL StatusBarQsIconsHooks: missing " + CLASS_ICON_MANAGER);
            return false;
        }
        try {
            int count = XposedBridge.hookAllMethods(cls, "addHolder", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length < 4
                            || !(param.args[1] instanceof String slot)
                            || !(param.args[2] instanceof Boolean blocked)) {
                        return;
                    }
                    Object controller = safeGetObjectField(param.thisObject, "mController");
                    if (controller != null) {
                        trackController(controller);
                    }
                    if (!blocked || !isEnabled()) return;

                    Object location = safeGetObjectField(param.thisObject, "mLocation");
                    if (!isQsLocation(location)) return;

                    // Preserve enterprise/OEM policy blocks (mIconHidePolicyList);
                    // only unblock slots hidden by the user's icon_blacklist (mIconHideList).
                    if (isBlockedByPolicy(controller, slot)) return;

                    // Note: IconManager.addHolder still checks this.mBlockList right after
                    // beforeHookedMethod, so ColorOS's QS-specific mBlockList stays intact.
                    param.args[2] = Boolean.FALSE;
                }
            }).size();
            return count > 0;
        } catch (Throwable t) {
            log("HOOK FAIL StatusBarQsIconsHooks IconManager: " + t);
            return false;
        }
    }

    private static boolean hookConnectivityRepository(ClassLoader loader) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLASS_CONNECTIVITY_TUNABLE, loader);
        if (cls == null) return false;
        try {
            int count = XposedBridge.hookAllMethods(cls, "onTuningChanged", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length < 2 || !ICON_BLACKLIST_KEY.equals(param.args[0])) return;
                    if (!Boolean.TRUE.equals(replayingConnectivity.get())) {
                        String raw = (param.args[1] instanceof String s) ? s : NULL_VALUE_SENTINEL;
                        synchronized (connectivityCallbacks) {
                            connectivityCallbacks.put(param.thisObject, raw);
                        }
                    }
                    if (isEnabled() && param.args[1] instanceof String) {
                        // Emit empty forceHiddenSlots so QS Wifi/Mobile/Airplane/Ethernet views
                        // stay active; non-QS StatusIconContainers hide them via ignoredSlots.
                        param.args[1] = "";
                    }
                }
            }).size();
            return count > 0;
        } catch (Throwable t) {
            log("HOOK FAIL StatusBarQsIconsHooks ConnectivityRepositoryImpl: " + t);
            return false;
        }
    }

    private static boolean hookSignalPolicy(ClassLoader loader) {
        Class<?> cls = XposedHelpers.findClassIfExists(CLASS_SIGNAL_POLICY, loader);
        if (cls == null) return false;
        try {
            int count = XposedBridge.hookAllMethods(cls, "onTuningChanged", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length < 2 || !ICON_BLACKLIST_KEY.equals(param.args[0])) return;
                    if (!Boolean.TRUE.equals(replayingSignalPolicy.get())) {
                        String raw = (param.args[1] instanceof String s) ? s : NULL_VALUE_SENTINEL;
                        synchronized (signalPolicies) {
                            signalPolicies.put(param.thisObject, raw);
                        }
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.args.length < 2 || !ICON_BLACKLIST_KEY.equals(param.args[0])) return;
                    if (!isEnabled()) return;
                    try {
                        XposedHelpers.setBooleanField(param.thisObject, "mHideAirplane", false);
                    } catch (Throwable ignored) {
                    }
                }
            }).size();
            return count > 0;
        } catch (Throwable t) {
            log("HOOK FAIL StatusBarQsIconsHooks StatusBarSignalPolicy: " + t);
            return false;
        }
    }

    private static boolean isBlockedByPolicy(Object controller, String slot) {
        if (controller == null || slot == null) return false;
        Object policyList = safeGetObjectField(controller, "mIconHidePolicyList");
        return policyList instanceof Collection<?> col && col.contains(slot);
    }

    private static Set<String> computeHiddenPipelineSlots(Object controller, boolean enabled) {
        if (!enabled || controller == null) return Collections.emptySet();
        Object hideListObj = safeGetObjectField(controller, "mIconHideList");
        if (!(hideListObj instanceof Collection<?> hideList) || hideList.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> result = new HashSet<>();
        if (hideList.contains("wifi")) {
            result.add("wifi");
        }
        if (hideList.contains("mobile")) {
            result.add("mobile");
            result.add("stacked_mobile");
        }
        if (hideList.contains("airplane")) {
            result.add("airplane");
        }
        if (hideList.contains("ethernet")) {
            result.add("ethernet");
        }
        return result;
    }

    private static void syncControllerIgnoredSlots(Object controller, boolean enabled) {
        if (controller == null) return;
        Object groupsObj = safeGetObjectField(controller, "mIconGroups");
        if (!(groupsObj instanceof List<?> groups)) return;
        Set<String> desiredForStatusBar = computeHiddenPipelineSlots(controller, enabled);
        for (Object manager : new ArrayList<>(groups)) {
            if (manager != null) {
                applyManagerIgnoredSlots(manager, desiredForStatusBar);
            }
        }
    }

    private static void syncSingleManagerIgnoredSlots(Object controller, Object manager, boolean enabled) {
        if (controller == null || manager == null) return;
        Set<String> desiredForStatusBar = computeHiddenPipelineSlots(controller, enabled);
        applyManagerIgnoredSlots(manager, desiredForStatusBar);
    }

    private static void applyManagerIgnoredSlots(Object manager, Set<String> desiredForStatusBar) {
        Object groupObj = safeGetObjectField(manager, "mGroup");
        if (!(groupObj instanceof ViewGroup group)) return;
        Object location = safeGetObjectField(manager, "mLocation");

        Set<String> target = (isQsLocation(location) || isCarrierGroupLocation(location))
                ? Collections.emptySet()
                : desiredForStatusBar;

        Set<String> previous;
        synchronized (managedIgnoredSlots) {
            Set<String> existing = managedIgnoredSlots.get(group);
            previous = existing != null ? new HashSet<>(existing) : Collections.emptySet();
        }

        if (previous.equals(target)) return;

        for (String slot : previous) {
            if (!target.contains(slot)) {
                try {
                    XposedHelpers.callMethod(group, "removeIgnoredSlot", slot);
                } catch (Throwable ignored) {
                }
            }
        }
        for (String slot : target) {
            if (!previous.contains(slot)) {
                try {
                    XposedHelpers.callMethod(group, "addIgnoredSlot", slot);
                } catch (Throwable ignored) {
                }
            }
        }

        synchronized (managedIgnoredSlots) {
            if (target.isEmpty()) {
                managedIgnoredSlots.remove(group);
            } else {
                managedIgnoredSlots.put(group, new HashSet<>(target));
            }
        }
    }

    private static void clearAllManagedIgnoredSlots() {
        List<Object[]> entries = new ArrayList<>();
        synchronized (managedIgnoredSlots) {
            for (Map.Entry<ViewGroup, Set<String>> e : managedIgnoredSlots.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    entries.add(new Object[]{e.getKey(), new HashSet<>(e.getValue())});
                }
            }
            managedIgnoredSlots.clear();
        }
        for (Object[] entry : entries) {
            ViewGroup group = (ViewGroup) entry[0];
            @SuppressWarnings("unchecked")
            Set<String> slots = (Set<String>) entry[1];
            for (String slot : slots) {
                try {
                    XposedHelpers.callMethod(group, "removeIgnoredSlot", slot);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    public static void refresh() {
        main.post(() -> {
            boolean enabled = isEnabled();
            Boolean prev = lastAppliedEnabled;
            if (prev != null && prev == enabled) return;
            lastAppliedEnabled = enabled;
            // On first settings snapshot load, avoid churning SystemUI if feature is disabled.
            if (prev == null && !enabled) return;
            applyStateOnMain(enabled);
        });
    }

    private static void applyStateOnMain(boolean enabled) {
        replayConnectivityCallbacks();
        replaySignalPolicies();

        List<Object> ctrlSnapshot;
        synchronized (controllers) {
            ctrlSnapshot = new ArrayList<>(controllers.keySet());
        }
        for (Object controller : ctrlSnapshot) {
            if (controller == null) continue;
            try {
                syncControllerIgnoredSlots(controller, enabled);
                XposedHelpers.callMethod(controller, "refreshStatusBarIconList");
            } catch (Throwable t) {
                log("StatusBarQsIconsHooks refreshStatusBarIconList failed: " + t);
            }
        }
        if (!enabled) {
            clearAllManagedIgnoredSlots();
        }
    }

    private static void replayConnectivityCallbacks() {
        List<Object[]> entries = new ArrayList<>();
        synchronized (connectivityCallbacks) {
            for (Map.Entry<Object, String> e : connectivityCallbacks.entrySet()) {
                if (e.getKey() != null) {
                    entries.add(new Object[]{e.getKey(), e.getValue()});
                }
            }
        }
        if (entries.isEmpty()) return;
        Boolean prev = replayingConnectivity.get();
        replayingConnectivity.set(Boolean.TRUE);
        try {
            for (Object[] entry : entries) {
                String raw = NULL_VALUE_SENTINEL.equals(entry[1]) ? null : (String) entry[1];
                try {
                    XposedHelpers.callMethod(entry[0], "onTuningChanged",
                            new Class<?>[]{String.class, String.class}, ICON_BLACKLIST_KEY, raw);
                } catch (Throwable t) {
                    log("StatusBarQsIconsHooks replay connectivity failed: " + t);
                }
            }
        } finally {
            if (prev == null) replayingConnectivity.remove();
            else replayingConnectivity.set(prev);
        }
    }

    private static void replaySignalPolicies() {
        List<Object[]> entries = new ArrayList<>();
        synchronized (signalPolicies) {
            for (Map.Entry<Object, String> e : signalPolicies.entrySet()) {
                if (e.getKey() != null) {
                    entries.add(new Object[]{e.getKey(), e.getValue()});
                }
            }
        }
        if (entries.isEmpty()) return;
        Boolean prev = replayingSignalPolicy.get();
        replayingSignalPolicy.set(Boolean.TRUE);
        try {
            for (Object[] entry : entries) {
                String raw = NULL_VALUE_SENTINEL.equals(entry[1]) ? null : (String) entry[1];
                try {
                    XposedHelpers.callMethod(entry[0], "onTuningChanged",
                            new Class<?>[]{String.class, String.class}, ICON_BLACKLIST_KEY, raw);
                } catch (Throwable t) {
                    log("StatusBarQsIconsHooks replay signalPolicy failed: " + t);
                }
            }
        } finally {
            if (prev == null) replayingSignalPolicy.remove();
            else replayingSignalPolicy.set(prev);
        }
    }

    public static Object captureHotReloadHosts() {
        List<Object> ctrlList;
        synchronized (controllers) {
            ctrlList = new ArrayList<>(controllers.keySet());
        }
        List<Object[]> connList = new ArrayList<>();
        synchronized (connectivityCallbacks) {
            for (Map.Entry<Object, String> e : connectivityCallbacks.entrySet()) {
                if (e.getKey() != null) connList.add(new Object[]{e.getKey(), e.getValue()});
            }
        }
        List<Object[]> sigList = new ArrayList<>();
        synchronized (signalPolicies) {
            for (Map.Entry<Object, String> e : signalPolicies.entrySet()) {
                if (e.getKey() != null) sigList.add(new Object[]{e.getKey(), e.getValue()});
            }
        }
        return new Object[]{ctrlList, connList, sigList};
    }

    public static void restoreHotReloadHosts(Object state) {
        if (state instanceof Object[] arr && arr.length >= 3) {
            if (arr[0] instanceof List<?> ctrlList) {
                synchronized (controllers) {
                    for (Object c : ctrlList) {
                        if (c != null) controllers.put(c, Boolean.TRUE);
                    }
                }
            }
            if (arr[1] instanceof List<?> connList) {
                synchronized (connectivityCallbacks) {
                    for (Object item : connList) {
                        if (item instanceof Object[] pair && pair.length >= 2 && pair[0] != null) {
                            connectivityCallbacks.put(pair[0], (String) pair[1]);
                        }
                    }
                }
            }
            if (arr[2] instanceof List<?> sigList) {
                synchronized (signalPolicies) {
                    for (Object item : sigList) {
                        if (item instanceof Object[] pair && pair.length >= 2 && pair[0] != null) {
                            signalPolicies.put(pair[0], (String) pair[1]);
                        }
                    }
                }
            }
        }
        lastAppliedEnabled = null;
        refresh();
    }

    public static void cleanupForHotReload() {
        main.removeCallbacksAndMessages(null);
        // Restore stock state cleanly before detaching hooks.
        clearAllManagedIgnoredSlots();
        boolean wasEnabled = Boolean.TRUE.equals(lastAppliedEnabled);
        lastAppliedEnabled = Boolean.FALSE;
        if (wasEnabled) {
            // Replay with feature temporarily considered disabled via cleanup flag.
            // Since cleanup runs while hooks are still installed, we restore state
            // explicitly without letting our hooks block the replay.
            restoreStockOnCleanup();
        }
        synchronized (controllers) { controllers.clear(); }
        synchronized (connectivityCallbacks) { connectivityCallbacks.clear(); }
        synchronized (signalPolicies) { signalPolicies.clear(); }
        lastAppliedEnabled = null;
    }

    private static void restoreStockOnCleanup() {
        replayConnectivityCallbacks();
        replaySignalPolicies();
        List<Object> ctrlSnapshot;
        synchronized (controllers) {
            ctrlSnapshot = new ArrayList<>(controllers.keySet());
        }
        for (Object controller : ctrlSnapshot) {
            if (controller == null) continue;
            try {
                syncControllerIgnoredSlots(controller, false);
                XposedHelpers.callMethod(controller, "refreshStatusBarIconList");
            } catch (Throwable ignored) {
            }
        }
    }

    private static Object safeGetObjectField(Object target, String fieldName) {
        if (target == null) return null;
        try {
            return XposedHelpers.getObjectField(target, fieldName);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
