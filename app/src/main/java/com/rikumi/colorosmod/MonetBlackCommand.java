package com.rikumi.colorosmod;

import android.content.Context;
import android.content.res.Resources;
import android.os.Build;
import android.os.Looper;
import android.util.TypedValue;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipFile;

/** Executed only by su/app_process. Uses OMS transactions; never edits theme settings or system files. */
public final class MonetBlackCommand {
    private static final String PREFIX = "colorosmod_monet_oled_";
    private static final String OWNER = "android";
    private record OverlayUser(Object identifier, int user) {}

    public static void main(String[] args) {
        try {
            execute(args);
            System.out.println("MONET_BLACK_OK");
            System.exit(0);
        } catch (Throwable error) {
            while (error instanceof java.lang.reflect.InvocationTargetException && error.getCause() != null) error = error.getCause();
            System.err.println("MONET_BLACK_ERROR: " + error);
            System.exit(1);
        }
    }

    static void execute(String[] args) throws Exception {
        String operation = args.length >= 1 ? args[0] : "";
        boolean isStatus = operation.equals("status") && (args.length == 1 || args.length == 2);
        boolean isEnable = operation.equals("enable") && args.length == 2;
        boolean isDisable = operation.equals("disable") && args.length == 2;
        if (!isEnable && !isDisable && !isStatus)
            throw new IllegalArgumentException("Expected enable/disable/status and module APK");
        if (Build.VERSION.SDK_INT < 34) throw new UnsupportedOperationException("Android 14 or newer required");
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object activityThread = thread.getMethod("systemMain").invoke(null);
        Context context = (Context) thread.getMethod("getSystemContext").invoke(activityThread);
        int user = (Integer) Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
        Set<Integer> users = new LinkedHashSet<>(); users.add(user);
        Object userManager = context.getSystemService(Context.USER_SERVICE);
        if (userManager != null) {
            List<?> profiles = (List<?>) userManager.getClass().getMethod("getProfiles", int.class).invoke(userManager, user);
            for (Object profile : profiles) users.add(profile.getClass().getField("id").getInt(profile));
        }
        Class<?> binder = Class.forName("android.os.IBinder");
        Object serviceBinder = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "overlay");
        Class<?> serviceType = Class.forName("android.content.om.IOverlayManager");
        Object service = Class.forName("android.content.om.IOverlayManager$Stub").getMethod("asInterface", binder).invoke(null, serviceBinder);
        if (service == null) throw new IllegalStateException("Overlay service unavailable");
        Class<?> identifierType = Class.forName("android.content.om.OverlayIdentifier");
        Class<?> transactionType = Class.forName("android.content.om.OverlayManagerTransaction");
        Class<?> transactionBuilderType = Class.forName("android.content.om.OverlayManagerTransaction$Builder");
        Object transaction = transactionBuilderType.getConstructor().newInstance();
        Method getInfo = serviceType.getMethod("getOverlayInfoByIdentifier", identifierType, int.class);
        Method unregister = transactionBuilderType.getMethod("unregisterFabricatedOverlay", identifierType);
        Method setEnabled = transactionBuilderType.getMethod("setEnabled", identifierType, boolean.class, int.class);
        Method buildTransaction = transactionBuilderType.getMethod("build");
        Method commit = serviceType.getMethod("commit", transactionType);
        if (isStatus) {
            boolean active = false;
            for (String target : new String[]{"android", "com.android.systemui"}) {
                String name = PREFIX + (target.equals("android") ? "framework" : "systemui") + "_u" + user;
                Object identifier = identifierType.getConstructor(String.class, String.class).newInstance(OWNER, name);
                if (existsForAnyUser(service, getInfo, identifier, users)) {
                    active = true;
                    break;
                }
            }
            System.out.println(active ? "MONET_BLACK_ACTIVE=1" : "MONET_BLACK_ACTIVE=0");
            return;
        }
        List<Object> identifiers = new ArrayList<>();
        List<MonetBlackPalette.Entry> palette = List.of();
        if (isEnable) {
            try (ZipFile apk = new ZipFile(args[1])) {
                String asset = "assets/monet/tuned-oled-black-" + (Build.VERSION.SDK_INT >= 35 ? "35" : "34") + ".tsv";
                if (apk.getEntry(asset) == null) throw new IllegalStateException("Built-in Monet palette missing");
                palette = MonetBlackPalette.read(new InputStreamReader(apk.getInputStream(apk.getEntry(asset)), StandardCharsets.US_ASCII));
            }
        }
        for (String target : new String[]{"android", "com.android.systemui"}) {
            String name = PREFIX + (target.equals("android") ? "framework" : "systemui") + "_u" + user;
            Object identifier = identifierType.getConstructor(String.class, String.class).newInstance(OWNER, name);
            identifiers.add(identifier);
            // Rebuild from a clean OMS registration on every apply. This also recovers
            // fabricated overlays left behind by a previous module installation.
            if (existsForAnyUser(service, getInfo, identifier, users))
                unregister.invoke(transaction, identifier);
            if (isDisable) continue;
            Resources resources = context.getPackageManager().getResourcesForApplication(target);
            Class<?> builderType = Class.forName("android.content.om.FabricatedOverlay$Builder");
            Object overlay = builderType.getConstructor(String.class, String.class, String.class).newInstance(OWNER, name, target);
            Method put = builderType.getMethod("setResourceValue", String.class, int.class, int.class, String.class);
            int count = 0;
            for (MonetBlackPalette.Entry entry : palette) {
                if (!entry.target().equals(target)) continue;
                int id = resources.getIdentifier(entry.name(), entry.type(), target);
                // A ROM can omit tokens or inherit framework resources in SystemUI. The framework
                // overlay already handles inherited resources, so never register them twice.
                if (id == 0 || !resources.getResourcePackageName(id).equals(target)) continue;
                if (target.equals("android") && (entry.name().startsWith("settingslib_materialColor")
                        || entry.name().startsWith("materialColor") || entry.name().startsWith("customColor"))) {
                    TypedValue original = new TypedValue(); resources.getValue(id, original, false);
                    if (original.type == TypedValue.TYPE_REFERENCE) continue;
                }
                put.invoke(overlay, resources.getResourceName(id), entry.type().equals("color") ? 0x1c : 0x12,
                        entry.value(), entry.configuration());
                count++;
            }
            if (count == 0) {
                if (target.equals("android")) throw new IllegalStateException("No system Monet resources found");
                identifiers.remove(identifier);
                continue;
            }
            Object fabricated = builderType.getMethod("build").invoke(overlay);
            transactionBuilderType.getMethod("registerFabricatedOverlay", Class.forName("android.content.om.FabricatedOverlay"))
                    .invoke(transaction, fabricated);
        }
        Object built = buildTransaction.invoke(transaction);
        commit.invoke(service, built);
        List<OverlayUser> checks = new ArrayList<>();
        if (isEnable) {
            try {
                Object activation = transactionBuilderType.getConstructor().newInstance();
                for (Object identifier : identifiers) for (int profile : users) {
                    Object info = getInfo.invoke(service, identifier, profile);
                    // OMS registers fabricated overlays only for users present in its settings,
                    // and reports STATE_MISSING_TARGET when a secondary profile (such as ColorOS
                    // MultiApp user 999) does not have the target package installed.
                    if (info == null || isMissingTarget(info)) {
                        if (profile == user) {
                            throw new IllegalStateException(info == null
                                    ? "System did not register Monet overlay for user " + profile
                                    : "Monet overlay target missing for user " + profile);
                        }
                        continue;
                    }
                    setEnabled.invoke(activation, identifier, true, profile);
                    checks.add(new OverlayUser(identifier, profile));
                }
                if (checks.isEmpty()) throw new IllegalStateException("No Monet overlays eligible to enable");
                commit.invoke(service, buildTransaction.invoke(activation));
                for (OverlayUser check : checks) {
                    Object info = getInfo.invoke(service, check.identifier(), check.user());
                    if (check.user() != user && info != null && isMissingTarget(info)) continue;
                    if (info == null || !Boolean.TRUE.equals(info.getClass().getMethod("isEnabled").invoke(info)))
                        throw new IllegalStateException("System rejected Monet overlay for user " + check.user());
                }
            } catch (Exception | Error error) {
                try {
                    rollback(service, transactionBuilderType, unregister, buildTransaction, commit, getInfo, identifiers, users);
                } catch (Exception | Error rollbackError) {
                    error.addSuppressed(rollbackError);
                }
                throw error;
            }
        } else {
            for (Object identifier : identifiers) for (int profile : users) {
                if (getInfo.invoke(service, identifier, profile) != null)
                    throw new IllegalStateException("System did not remove Monet overlay for user " + profile);
            }
        }
    }

    private static boolean existsForAnyUser(Object service, Method getInfo, Object identifier, Set<Integer> users)
            throws ReflectiveOperationException {
        for (int profile : users) {
            if (getInfo.invoke(service, identifier, profile) != null) return true;
        }
        return false;
    }

    private static boolean isMissingTarget(Object info) {
        if (info == null) return false;
        Class<?> infoType = info.getClass();
        int missingState = 0;
        try {
            missingState = infoType.getField("STATE_MISSING_TARGET").getInt(null);
        } catch (ReflectiveOperationException ignored) {
        }
        Integer state = null;
        try {
            state = infoType.getField("state").getInt(info);
        } catch (ReflectiveOperationException ignored) {
            try {
                Object value = infoType.getMethod("getState").invoke(info);
                if (value instanceof Integer parsed) state = parsed;
            } catch (ReflectiveOperationException ignoredToo) {
            }
        }
        if (state == null) return false;
        if (state == missingState) return true;
        try {
            return "STATE_MISSING_TARGET".equals(infoType.getMethod("stateToString", int.class).invoke(null, state));
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static void rollback(
            Object service,
            Class<?> transactionBuilderType,
            Method unregister,
            Method buildTransaction,
            Method commit,
            Method getInfo,
            List<Object> identifiers,
            Set<Integer> users) throws ReflectiveOperationException {
        Object cleanup = transactionBuilderType.getConstructor().newInstance();
        boolean any = false;
        for (Object identifier : identifiers) {
            if (existsForAnyUser(service, getInfo, identifier, users)) {
                unregister.invoke(cleanup, identifier);
                any = true;
            }
        }
        if (any) commit.invoke(service, buildTransaction.invoke(cleanup));
    }
    private MonetBlackCommand() {}
}
