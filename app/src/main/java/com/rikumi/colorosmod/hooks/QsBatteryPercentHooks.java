package com.rikumi.colorosmod.hooks;

import static com.rikumi.colorosmod.XposedInit.log;
import static com.rikumi.colorosmod.XposedInit.readBoolCached;

import android.content.Context;
import android.os.Handler;
import android.os.LocaleList;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;

import com.rikumi.colorosmod.xposed.XC_LoadPackage;
import com.rikumi.colorosmod.xposed.XC_MethodHook;
import com.rikumi.colorosmod.xposed.XposedBridge;
import com.rikumi.colorosmod.xposed.XposedHelpers;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;

/**
 * Forces the battery percentage text ({@code battery_percentage_view}) to stay
 * visible inside the Control Center / Quick Settings header ({@code QS} /
 * {@code qsSplit}), even when the system status bar hides battery percentage
 * ({@code display_power_percent == 0}), matching iOS Control Center behavior.
 *
 * <p>Uses ColorOS's native {@code BatteryViewBinder#bind$updatePercentOutView}
 * pipeline by substituting an immutable {@code PercentOutIcon} copy with
 * {@code isVisible = true}, so the regular status bar, lock screen, and shared
 * Flow state remain untouched, while native typography, tinting, layout, and
 * {@link StatusBarExtrasHooks} (percent sign hiding) continue to work seamlessly.
 */
public final class QsBatteryPercentHooks {
    public static final String KEY = "qs_show_battery_percent_enabled";

    private static final String CLASS_BATTERY_VIEW_BINDER =
            "com.oplus.systemui.statusbar.pipeline.battery.ui.binder.BatteryViewBinder";
    private static final String CLASS_PERCENT_OUT_ICON =
            "com.oplus.systemui.statusbar.pipeline.battery.ui.model.PercentOutIcon";
    private static final String CLASS_STAT_BATTERY_VIEW =
            "com.oplus.systemui.statusbar.pipeline.battery.ui.view.StatBatteryMeterView";
    private static final String CLASS_QS_HEADER =
            "com.oplus.systemui.qs.OplusQuickStatusBarHeader";

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<View, TrackedBattery> tracked = new WeakHashMap<>();
    private static final ThreadLocal<Boolean> replaying = new ThreadLocal<>();

    private static volatile Class<?> binderClass;
    private static volatile Method updatePercentOutMethod;
    private static volatile boolean forceDisable;

    private static final class TrackedBattery {
        TextView percentView;
        Object lastOriginalIcon;
    }

    private QsBatteryPercentHooks() {}

    public static void hook(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.classLoader == null) return;
        forceDisable = false;
        ClassLoader loader = lpparam.classLoader;

        Class<?> binder = XposedHelpers.findClassIfExists(CLASS_BATTERY_VIEW_BINDER, loader);
        Class<?> percentIcon = XposedHelpers.findClassIfExists(CLASS_PERCENT_OUT_ICON, loader);
        binderClass = binder;
        updatePercentOutMethod = resolveUpdatePercentOutMethod(binder);

        boolean updateHookOk = false;
        boolean bindHookOk = false;
        boolean headerHookOk = false;

        if (binder != null && percentIcon != null) {
            updateHookOk = hookUpdatePercentOutView(binder, percentIcon);
            bindHookOk = hookBind(binder);
        }
        headerHookOk = hookQsHeaderInflate(loader);

        log("HOOK QsBatteryPercentHooks (update=" + updateHookOk
                + ", bind=" + bindHookOk
                + ", header=" + headerHookOk + ")");
    }

    private static boolean isEnabled() {
        return !forceDisable && readBoolCached(KEY, false);
    }

    private static boolean hookUpdatePercentOutView(Class<?> binder, Class<?> percentIconCls) {
        try {
            int count = XposedBridge.hookAllMethods(binder, "bind$updatePercentOutView", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.method instanceof Method m && updatePercentOutMethod == null) {
                        updatePercentOutMethod = m;
                    }
                    if (param.args == null || param.args.length < 2) return;

                    TextView percentView = null;
                    View batteryView = null;
                    int iconIndex = -1;
                    Object iconObj = null;

                    for (int i = 0; i < param.args.length; i++) {
                        Object arg = param.args[i];
                        if (arg == null) continue;
                        if (percentView == null && arg instanceof TextView tv) {
                            percentView = tv;
                        } else if (iconIndex < 0 && percentIconCls.isInstance(arg)) {
                            iconIndex = i;
                            iconObj = arg;
                        } else if (batteryView == null && arg instanceof View v && !(arg instanceof TextView)) {
                            batteryView = v;
                        }
                    }

                    if (batteryView == null && percentView != null) {
                        batteryView = findEnclosingBatteryView(percentView);
                    }
                    if (batteryView == null || iconIndex < 0 || iconObj == null) return;
                    if (!isControlCenterBattery(batteryView, null)) return;

                    if (!Boolean.TRUE.equals(replaying.get())) {
                        track(batteryView, percentView, iconObj);
                    }

                    if (!isEnabled()) return;
                    if (!shouldForcePercentInQs(batteryView.getContext())) return;
                    if (safeGetBooleanField(iconObj, "isVisible", true)) return;

                    Object visibleCopy = makeVisibleCopy(iconObj, percentIconCls);
                    if (visibleCopy != null) {
                        param.args[iconIndex] = visibleCopy;
                    }
                }
            }).size();
            return count > 0;
        } catch (Throwable t) {
            log("HOOK FAIL QsBatteryPercentHooks bind$updatePercentOutView: " + t);
            return false;
        }
    }

    private static boolean hookBind(Class<?> binder) {
        try {
            int count = XposedBridge.hookAllMethods(binder, "bind", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || param.args == null || param.args.length == 0) return;
                    View batteryView = null;
                    Object viewModel = null;
                    for (Object arg : param.args) {
                        if (arg == null) continue;
                        if (batteryView == null && arg instanceof View v && !(arg instanceof TextView)) {
                            batteryView = v;
                        } else if (viewModel == null && !(arg instanceof View)) {
                            viewModel = arg;
                        }
                    }
                    if (batteryView == null) return;
                    if (!isControlCenterBattery(batteryView, viewModel)) return;

                    TextView percentView = findPercentTextView(batteryView);
                    Object currentIcon = safeGetObjectField(batteryView, "batteryPercentOut");
                    track(batteryView, percentView, currentIcon);

                    if (isEnabled()) {
                        final View target = batteryView;
                        main.post(() -> replaySingle(target));
                    }
                }
            }).size();
            return count > 0;
        } catch (Throwable t) {
            log("HOOK FAIL QsBatteryPercentHooks bind: " + t);
            return false;
        }
    }

    private static boolean hookQsHeaderInflate(ClassLoader loader) {
        Class<?> headerCls = XposedHelpers.findClassIfExists(CLASS_QS_HEADER, loader);
        if (headerCls == null) return false;
        try {
            int count = XposedBridge.hookAllMethods(headerCls, "onFinishInflate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || !(param.thisObject instanceof View header)) return;
                    View batteryView = findQsBatteryInRoot(header);
                    if (batteryView == null) return;
                    track(batteryView, findPercentTextView(batteryView),
                            safeGetObjectField(batteryView, "batteryPercentOut"));
                    if (isEnabled()) {
                        main.post(() -> replaySingle(batteryView));
                    }
                }
            }).size();
            return count > 0;
        } catch (Throwable t) {
            log("HOOK FAIL QsBatteryPercentHooks OplusQuickStatusBarHeader: " + t);
            return false;
        }
    }

    private static boolean shouldForcePercentInQs(Context context) {
        if (context == null) return false;
        try {
            // 0 = hidden, 1 = inside battery icon, 2 = outside battery icon.
            // Avoid duplicating a second percentage when the user already selected inside-icon (1).
            int percentMode = Settings.System.getInt(
                    context.getContentResolver(), "display_power_percent", 0);
            return percentMode != 1;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean isControlCenterBattery(View batteryView, Object viewModel) {
        if (batteryView == null) return false;

        String vmTag = extractModuleTag(viewModel);
        if (vmTag != null) {
            String lower = vmTag.toLowerCase(Locale.ROOT);
            if (lower.startsWith("home") || lower.startsWith("keyguard")) return false;
            if (lower.contains("qs")) return true;
        }

        Object viewTagObj = safeGetObjectField(batteryView, "moduleTAG");
        if (viewTagObj instanceof String viewTag && !viewTag.isEmpty()) {
            String lower = viewTag.toLowerCase(Locale.ROOT);
            if (lower.startsWith("home") || lower.startsWith("keyguard")) return false;
            if (lower.contains("qs")) return true;
        }

        String idName = resourceEntryName(batteryView);
        if ("batteryRemainingIcon".equals(idName)) return true;

        for (View cur = batteryView; cur != null; cur = parentView(cur)) {
            String clsName = cur.getClass().getName();
            String curId = resourceEntryName(cur);
            if (clsName.contains(".qs.")
                    || clsName.contains("QuickStatusBarHeader")
                    || clsName.contains("SplitShadeHeader")
                    || "qs_header".equals(curId)
                    || "qs_status_bar_container_layout".equals(curId)
                    || "quick_qs_status_icons".equals(curId)) {
                return true;
            }
            if (clsName.contains("PhoneStatusBarView")
                    || clsName.contains("KeyguardStatusBarView")
                    || clsName.contains("CollapsedStatusBar")
                    || "status_bar".equals(curId)
                    || "keyguard_status_bar".equals(curId)
                    || "keyguard_header".equals(curId)) {
                return false;
            }
        }
        return false;
    }

    private static String extractModuleTag(Object viewModel) {
        if (viewModel == null) return null;
        try {
            Object tag = XposedHelpers.callMethod(viewModel, "getModuleTag");
            if (tag instanceof String s && !s.isEmpty()) return s;
        } catch (Throwable ignored) {
        }
        Object field = safeGetObjectField(viewModel, "moduleTag");
        return field instanceof String s && !s.isEmpty() ? s : null;
    }

    private static Object makeVisibleCopy(Object iconObj, Class<?> percentIconCls) {
        try {
            int level = XposedHelpers.getIntField(iconObj, "batteryLevel");
            int tintColor = XposedHelpers.getIntField(iconObj, "tintColor");
            Object localeList = safeGetObjectField(iconObj, "localeList");
            Class<?>[] sig = new Class<?>[]{boolean.class, int.class, int.class, LocaleList.class};
            try {
                return XposedHelpers.callMethod(iconObj, "copy", sig, Boolean.TRUE, level, tintColor, localeList);
            } catch (Throwable ignored) {
                return XposedHelpers.findConstructorExact(percentIconCls, sig)
                        .newInstance(Boolean.TRUE, level, tintColor, localeList);
            }
        } catch (Throwable t) {
            log("QsBatteryPercentHooks: makeVisibleCopy failed: " + t);
            return null;
        }
    }

    private static void track(View batteryView, TextView percentView, Object originalIcon) {
        if (batteryView == null) return;
        synchronized (tracked) {
            TrackedBattery entry = tracked.get(batteryView);
            if (entry == null) {
                entry = new TrackedBattery();
                tracked.put(batteryView, entry);
            }
            if (percentView != null) {
                entry.percentView = percentView;
            }
            if (originalIcon != null) {
                entry.lastOriginalIcon = originalIcon;
            }
        }
    }

    private static View findEnclosingBatteryView(View view) {
        for (View cur = parentView(view); cur != null; cur = parentView(cur)) {
            String name = cur.getClass().getName();
            if (CLASS_STAT_BATTERY_VIEW.equals(name) || name.endsWith("BatteryMeterView")) {
                return cur;
            }
        }
        return null;
    }

    private static View findQsBatteryInRoot(View root) {
        if (root == null) return null;
        int id = root.getResources().getIdentifier("batteryRemainingIcon", "id", "com.android.systemui");
        if (id != 0) {
            View found = root.findViewById(id);
            if (found != null) return found;
        }
        return findStatBatteryRecursive(root);
    }

    private static View findStatBatteryRecursive(View node) {
        if (node == null) return null;
        if (CLASS_STAT_BATTERY_VIEW.equals(node.getClass().getName())) return node;
        if (node instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                View found = findStatBatteryRecursive(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static TextView findPercentTextView(View batteryView) {
        if (batteryView == null) return null;
        int id = batteryView.getResources().getIdentifier(
                "battery_percentage_view", "id", "com.android.systemui");
        if (id != 0) {
            View found = batteryView.findViewById(id);
            if (found instanceof TextView tv) return tv;
        }
        return null;
    }

    private static Method resolveUpdatePercentOutMethod(Class<?> binder) {
        if (binder == null) return null;
        try {
            for (Method m : binder.getDeclaredMethods()) {
                if ("bind$updatePercentOutView".equals(m.getName())) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void replaySingle(View batteryView) {
        if (batteryView == null) return;
        Method method = updatePercentOutMethod;
        if (method == null) {
            method = resolveUpdatePercentOutMethod(binderClass);
            updatePercentOutMethod = method;
        }
        if (method == null) return;

        TextView percentView = null;
        Object originalIcon = null;
        synchronized (tracked) {
            TrackedBattery entry = tracked.get(batteryView);
            if (entry != null) {
                percentView = entry.percentView;
                originalIcon = entry.lastOriginalIcon;
            }
        }
        if (percentView == null) {
            percentView = findPercentTextView(batteryView);
        }
        Object liveIcon = safeGetObjectField(batteryView, "batteryPercentOut");
        if (liveIcon != null) {
            originalIcon = liveIcon;
        }
        if (percentView == null || originalIcon == null) return;

        Class<?>[] paramTypes = method.getParameterTypes();
        Object[] args = new Object[paramTypes.length];
        for (int i = 0; i < paramTypes.length; i++) {
            Class<?> pt = paramTypes[i];
            if (pt.isInstance(percentView)) {
                args[i] = percentView;
            } else if (pt.isInstance(batteryView)) {
                args[i] = batteryView;
            } else if (pt.isInstance(originalIcon)) {
                args[i] = originalIcon;
            } else {
                return;
            }
        }

        Object receiver = null;
        if (!Modifier.isStatic(method.getModifiers()) && binderClass != null) {
            receiver = safeGetStaticObjectField(binderClass, "INSTANCE");
        }

        Boolean prev = replaying.get();
        replaying.set(Boolean.TRUE);
        try {
            method.setAccessible(true);
            method.invoke(receiver, args);
        } catch (Throwable t) {
            log("QsBatteryPercentHooks: replay failed: " + t);
        } finally {
            if (prev == null) replaying.remove();
            else replaying.set(prev);
        }
    }

    private static void replayAll() {
        List<View> views;
        synchronized (tracked) {
            views = new ArrayList<>(tracked.keySet());
        }
        for (View view : views) {
            replaySingle(view);
        }
    }

    public static void refresh() {
        Runnable task = QsBatteryPercentHooks::replayAll;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            main.post(task);
        }
    }

    public static Object captureHotReloadHosts() {
        List<View> views;
        synchronized (tracked) {
            views = new ArrayList<>(tracked.keySet());
        }
        return views;
    }

    public static void restoreHotReloadHosts(Object state) {
        if (!(state instanceof List<?> list)) return;
        for (Object item : list) {
            if (item instanceof View v && isControlCenterBattery(v, null)) {
                track(v, findPercentTextView(v), safeGetObjectField(v, "batteryPercentOut"));
            }
        }
        refresh();
    }

    public static void restoreInRoots(Object state) {
        if (state == null) return;
        List<View> roots = new ArrayList<>();
        collectViewsFromState(state, roots);
        for (View v : roots) {
            View root = v.getRootView();
            if (root != null) {
                discoverQsBatteries(root);
            }
        }
        refresh();
    }

    private static void collectViewsFromState(Object obj, List<View> out) {
        if (obj instanceof View v) {
            out.add(v);
        } else if (obj instanceof Object[] arr) {
            for (Object item : arr) collectViewsFromState(item, out);
        } else if (obj instanceof Iterable<?> it) {
            for (Object item : it) collectViewsFromState(item, out);
        }
    }

    private static void discoverQsBatteries(View node) {
        if (node == null) return;
        if (CLASS_STAT_BATTERY_VIEW.equals(node.getClass().getName())
                && isControlCenterBattery(node, null)) {
            track(node, findPercentTextView(node), safeGetObjectField(node, "batteryPercentOut"));
            return;
        }
        if (node instanceof ViewGroup vg) {
            for (int i = 0; i < vg.getChildCount(); i++) {
                discoverQsBatteries(vg.getChildAt(i));
            }
        }
    }

    public static void cleanupForHotReload() {
        main.removeCallbacksAndMessages(null);
        forceDisable = true;
        try {
            replayAll();
        } catch (Throwable t) {
            log("QsBatteryPercentHooks: cleanup replay failed: " + t);
        }
        synchronized (tracked) {
            tracked.clear();
        }
    }

    private static View parentView(View v) {
        if (v == null) return null;
        ViewParent p = v.getParent();
        return p instanceof View pv ? pv : null;
    }

    private static String resourceEntryName(View v) {
        if (v == null || v.getId() == View.NO_ID) return "";
        try {
            return v.getResources().getResourceEntryName(v.getId());
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static Object safeGetObjectField(Object obj, String fieldName) {
        if (obj == null) return null;
        try {
            return XposedHelpers.getObjectField(obj, fieldName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object safeGetStaticObjectField(Class<?> cls, String fieldName) {
        if (cls == null) return null;
        try {
            return XposedHelpers.getStaticObjectField(cls, fieldName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean safeGetBooleanField(Object obj, String fieldName, boolean fallback) {
        if (obj == null) return fallback;
        try {
            return XposedHelpers.getBooleanField(obj, fieldName);
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
