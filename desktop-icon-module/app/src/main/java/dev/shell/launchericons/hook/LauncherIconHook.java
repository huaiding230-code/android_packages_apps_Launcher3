package dev.shell.launchericons.hook;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ComponentInfo;
import android.content.pm.LauncherApps;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.UserHandle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Replaces only the icon Drawable supplied to Trebuchet's normal app-icon loading pipeline.
 * Labels continue to be overridden on ItemInfo after the original cache entry is applied.
 */
public final class LauncherIconHook extends XposedModule {
    public static final String TARGET_PACKAGE = "com.android.launcher3";
    public static final String PREFS_GROUP = "trebuchet_icon_overrides";
    private static final String TAG = "TrebuchetIconHook";
    private static final String CACHE_HOOK_ID = "trebuchet-icon-label-override";
    private static final String SOURCE_HOOK_ID = "trebuchet-icon-source-override";
    private static final String EXTRA_EDIT_COMPONENT = "dev.shell.launchericons.EDIT_COMPONENT";
    private static final String EXTRA_EDIT_USER_HASH = "dev.shell.launchericons.EDIT_USER_HASH";
    private static final String MODULE_PACKAGE = "dev.shell.launchericons";
    private static final String MODULE_ACTIVITY =
            "dev.shell.launchericons.MainActivity";

    private volatile SharedPreferences mPreferences;
    // SharedPreferences keeps listeners weakly; retain this callback for the hook lifetime.
    private final SharedPreferences.OnSharedPreferenceChangeListener mPreferenceListener =
            (preferences, key) -> onOverrideChanged(key);
    private final Map<Integer, UserHandle> mObservedUsers = new ConcurrentHashMap<>();
    // Mark components whose custom Drawable entered Trebuchet's native source-icon pipeline.
    private final Set<String> mNativeIconOverrides = ConcurrentHashMap.newKeySet();
    // Fallback preserves custom colour icons if this ROM does not call the hooked IconProvider path.
    private final Map<String, Object> mFallbackBitmapInfoCache = new ConcurrentHashMap<>();
    private volatile ClassLoader mTargetClassLoader;
    private volatile Object mIconCacheInstance;

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!TARGET_PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()) {
            return;
        }

        mTargetClassLoader = param.getClassLoader();
        try {
            if ((getFrameworkProperties() & PROP_CAP_REMOTE) == 0) {
                log(Log.WARN, TAG, "LSPosed Remote API is unavailable; icon override hook is skipped");
                return;
            }
            mPreferences = getRemotePreferences(PREFS_GROUP);
            mPreferences.registerOnSharedPreferenceChangeListener(mPreferenceListener);
            installIconCacheHook(mTargetClassLoader);
            installIconSourceHook(mTargetClassLoader);
            installLongPressEditMenuHooks(mTargetClassLoader);
            log(Log.INFO, TAG, "Hook installed for " + param.getPackageName());
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to initialize Trebuchet icon hook", error);
        }
    }

    /**
     * Keep label replacement at the cache-entry boundary. Icon replacement happens earlier,
     * through IconProvider, so Trebuchet itself creates and caches the themed BitmapInfo.
     */
    private void installIconCacheHook(ClassLoader classLoader) throws Exception {
        Class<?> cacheClass = Class.forName(
                "com.android.launcher3.icons.IconCache", false, classLoader);
        Class<?> itemClass = Class.forName(
                "com.android.launcher3.model.data.ItemInfoWithIcon", false, classLoader);

        Method target = null;
        for (Method candidate : cacheClass.getDeclaredMethods()) {
            Class<?>[] types = candidate.getParameterTypes();
            if ("applyCacheEntry".equals(candidate.getName())
                    && types.length == 2
                    && types[1].isAssignableFrom(itemClass)) {
                if (target != null) {
                    throw new NoSuchMethodException("Ambiguous IconCache.applyCacheEntry overload");
                }
                target = candidate;
            }
        }
        if (target == null) {
            throw new NoSuchMethodException(
                    "IconCache.applyCacheEntry(CacheEntry, ItemInfoWithIcon)");
        }

        hook(target)
                .setId(CACHE_HOOK_ID)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    mIconCacheInstance = chain.getThisObject();
                    try {
                        applyItemOverrides(chain.getArg(1), chain.getThisObject());
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Ignoring a label override error", error);
                    }
                    return result;
                });
    }

    /**
     * Hooks the exact method used by LauncherActivityCachingLogic to obtain the APK icon.
     * The returned Drawable is then passed unchanged to BaseIconFactory, which creates and
     * stores both the normal bitmap and the system-themed bitmap.
     */
    private void installIconSourceHook(ClassLoader classLoader) throws Exception {
        Class<?> requestClass = Class.forName(
                "com.android.launcher3.icons.cache.IconLoadRequest", false, classLoader);
        Method target = requestClass.getDeclaredMethod("getIcon", ComponentInfo.class);

        hook(target)
                .setId(SOURCE_HOOK_ID)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    try {
                        Drawable replacement = getCustomIconDrawable(
                                chain.getThisObject(), (ComponentInfo) chain.getArg(0));
                        if (replacement != null) {
                            return replacement;
                        }
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to supply a custom icon Drawable", error);
                    }
                    return chain.proceed();
                });
    }

    private final ThreadLocal<PopupIdentity> mActivePopupIdentity = new ThreadLocal<>();

    /**
     * Follow the official Android 17 app-icon path. PopupControllerForAppIcon.show()
     * creates the menu synchronously; PopupViewModel.init() receives the Compose items
     * during that same call, so the selected ItemInfo is carried only for that call.
     */
    private void installLongPressEditMenuHooks(ClassLoader classLoader) throws Exception {
        Class<?> popupControllerClass = Class.forName(
                "com.android.launcher3.popup.PopupControllerForAppIcon", false, classLoader);
        Method showPopupMethod = popupControllerClass.getDeclaredMethod("show", View.class);

        hook(showPopupMethod)
                .setId("trebuchet-app-icon-popup-context")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    PopupIdentity previous = mActivePopupIdentity.get();
                    try {
                        View icon = (View) chain.getArg(0);
                        PopupIdentity identity = getIconIdentity(icon.getTag(), icon);
                        if (identity != null) {
                            mActivePopupIdentity.set(identity);
                        } else {
                            mActivePopupIdentity.remove();
                        }
                        return chain.proceed();
                    } finally {
                        if (previous == null) {
                            mActivePopupIdentity.remove();
                        } else {
                            mActivePopupIdentity.set(previous);
                        }
                    }
                });

        Class<?> viewModelClass = Class.forName(
                "com.android.launcher3.popup.ui.PopupViewModel", false, classLoader);
        Class<?> launcherPrefsClass = Class.forName(
                "com.android.launcher3.LauncherPrefs", false, classLoader);
        Class<?> popupItemClass = Class.forName(
                "com.android.launcher3.popup.ui.PopupItem", false, classLoader);
        Class<?> popupCategoryClass = Class.forName(
                "com.android.launcher3.popup.PopupCategory", false, classLoader);
        Class<?> function0Class = Class.forName(
                "kotlin.jvm.functions.Function0", false, classLoader);

        Constructor<?> popupItemConstructor = popupItemClass.getDeclaredConstructor(
                int.class, int.class, function0Class, popupCategoryClass);
        popupItemConstructor.setAccessible(true);
        Object fixedCategory = popupCategoryClass.getField("SYSTEM_SHORTCUT_FIXED").get(null);

        Method initMethod = viewModelClass.getDeclaredMethod(
                "init", List.class, int.class, float.class, launcherPrefsClass);
        hook(initMethod)
                .setId("trebuchet-app-icon-compose-edit-item")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    PopupIdentity identity = mActivePopupIdentity.get();
                    if (identity == null) {
                        return chain.proceed();
                    }

                    List<?> current = (List<?>) chain.getArg(0);
                    ArrayList<Object> updated = new ArrayList<>(
                            current == null ? Collections.emptyList() : current);
                    updated.add(createComposeEditItem(
                            identity, popupItemConstructor, function0Class, fixedCategory,
                            classLoader));
                    return chain.proceed(new Object[] {
                            updated, chain.getArg(1), chain.getArg(2), chain.getArg(3)
                    });
                });

        // Android 17 keeps a View-based fallback when expandableLongPressMenu is disabled.
        installLegacyEditMenuHook(classLoader);
    }

    private Object createComposeEditItem(
            PopupIdentity identity,
            Constructor<?> popupItemConstructor,
            Class<?> function0Class,
            Object fixedCategory,
            ClassLoader classLoader) throws Exception {
        Object action = Proxy.newProxyInstance(
                classLoader,
                new Class<?>[] { function0Class },
                (proxy, method, args) -> {
                    if ("invoke".equals(method.getName())) {
                        launchModuleEditor(identity);
                        return Class.forName("kotlin.Unit", false, classLoader)
                                .getField("INSTANCE").get(null);
                    }
                    if ("toString".equals(method.getName())) return "TrebuchetEditAction";
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == (args == null ? null : args[0]);
                    }
                    return null;
                });
        return popupItemConstructor.newInstance(
                identity.iconResId, identity.labelResId, action, fixedCategory);
    }

    private final Map<Object, PopupIdentity> mInjectedShortcuts =
            Collections.synchronizedMap(new WeakHashMap<>());

    private void installLegacyEditMenuHook(ClassLoader classLoader) throws Exception {
        Class<?> shortcutClass = Class.forName(
                "com.android.launcher3.popup.SystemShortcut", false, classLoader);
        Class<?> removeShortcutClass = Class.forName(
                "com.android.launcher3.popup.SystemShortcut$RemoveApp", false, classLoader);
        Class<?> activityContextClass = Class.forName(
                "com.android.launcher3.views.ActivityContext", false, classLoader);
        Class<?> itemInfoClass = Class.forName(
                "com.android.launcher3.model.data.ItemInfo", false, classLoader);
        Class<?> popupContainerClass = Class.forName(
                "com.android.launcher3.popup.PopupContainerWithArrow", false, classLoader);

        Constructor<?> carrierConstructor = removeShortcutClass.getDeclaredConstructor(
                activityContextClass, itemInfoClass, View.class);
        carrierConstructor.setAccessible(true);

        Method legacyMethod = popupContainerClass.getDeclaredMethod(
                "populateAndShowRows", int.class, List.class);
        hook(legacyMethod)
                .setId("trebuchet-app-icon-legacy-edit-item")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    PopupIdentity identity = mActivePopupIdentity.get();
                    if (identity == null) return chain.proceed();

                    ArrayList<Object> updated = new ArrayList<>((List<?>) chain.getArg(1));
                    Object activityContext = activityContextClass.getMethod(
                            "lookupContext", Context.class)
                            .invoke(null, identity.originalView.getContext());
                    Object shortcut = carrierConstructor.newInstance(
                            activityContext, identity.itemInfo, identity.originalView);
                    mInjectedShortcuts.put(shortcut, identity);
                    updated.add(0, shortcut);
                    return chain.proceed(new Object[] {chain.getArg(0), updated});
                });

        Method setIconAndLabelMethod = shortcutClass.getDeclaredMethod(
                "setIconAndLabelFor", View.class, TextView.class);
        hook(setIconAndLabelMethod)
                .setId("trebuchet-app-icon-legacy-edit-label")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    PopupIdentity identity = mInjectedShortcuts.get(chain.getThisObject());
                    if (identity == null) return chain.proceed();
                    ((View) chain.getArg(0)).setBackgroundResource(identity.iconResId);
                    ((TextView) chain.getArg(1)).setText(identity.labelResId);
                    return null;
                });

        Method clickMethod = removeShortcutClass.getDeclaredMethod("onClick", View.class);
        hook(clickMethod)
                .setId("trebuchet-app-icon-legacy-edit-click")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    PopupIdentity identity = mInjectedShortcuts.remove(chain.getThisObject());
                    if (identity == null) return chain.proceed();
                    closePopupFromRow((View) chain.getArg(0));
                    launchModuleEditor(identity);
                    return null;
                });
    }

    private PopupIdentity getIconIdentity(Object itemInfo, View originalView) throws Exception {
        if (itemInfo == null || originalView == null) return null;

        Object componentObject = itemInfo.getClass()
                .getMethod("getTargetComponent").invoke(itemInfo);
        if (!(componentObject instanceof ComponentName)) return null;

        Object userObject = itemInfo.getClass().getField("user").get(itemInfo);
        if (!(userObject instanceof UserHandle)) return null;

        Context context = originalView.getContext();
        if (context == null) return null;

        int iconId = context.getResources().getIdentifier(
                "gm_edit_24", "drawable", TARGET_PACKAGE);
        int labelId = context.getResources().getIdentifier(
                "folder_hint_text", "string", TARGET_PACKAGE);
        if (iconId == 0 || labelId == 0) return null;

        return new PopupIdentity(
                (ComponentName) componentObject,
                (UserHandle) userObject,
                context,
                originalView,
                itemInfo,
                iconId,
                labelId);
    }

    private void closePopupFromRow(View clickedView) {
        Object parent = clickedView.getParent();
        while (parent instanceof View) {
            if ("com.android.launcher3.popup.PopupContainerWithArrow"
                    .equals(parent.getClass().getName())) {
                try {
                    parent.getClass().getMethod("close", boolean.class).invoke(parent, true);
                } catch (Throwable ignored) {
                    // The editor launch must not depend on popup dismissal succeeding.
                }
                return;
            }
            parent = ((View) parent).getParent();
        }
    }

    private void launchModuleEditor(PopupIdentity identity) {
        Intent intent = new Intent();
        intent.setClassName(MODULE_PACKAGE, MODULE_ACTIVITY);
        intent.putExtra(EXTRA_EDIT_COMPONENT, identity.component.flattenToString());
        intent.putExtra(EXTRA_EDIT_USER_HASH, identity.user.hashCode());
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        identity.context.startActivity(intent);
    }

    private static final class PopupIdentity {
        final ComponentName component;
        final UserHandle user;
        final Context context;
        final View originalView;
        final Object itemInfo;
        final int iconResId;
        final int labelResId;

        PopupIdentity(
                ComponentName component,
                UserHandle user,
                Context context,
                View originalView,
                Object itemInfo,
                int iconResId,
                int labelResId) {
            this.component = component;
            this.user = user;
            this.context = context;
            this.originalView = originalView;
            this.itemInfo = itemInfo;
            this.iconResId = iconResId;
            this.labelResId = labelResId;
        }
    }

    private void applyItemOverrides(Object item, Object iconCache) throws Exception {
        SharedPreferences preferences = mPreferences;
        if (preferences == null || item == null || iconCache == null) {
            return;
        }

        Object component = item.getClass().getMethod("getTargetComponent").invoke(item);
        if (component == null) {
            return;
        }
        UserHandle user = (UserHandle) item.getClass().getField("user").get(item);
        if (user == null) {
            return;
        }

        mObservedUsers.put(user.hashCode(), user);
        String flattened = (String) component.getClass()
                .getMethod("flattenToString").invoke(component);
        String key = user.hashCode() + ":" + flattened;

        String label = preferences.getString("label:" + key, null);
        if (label != null && !label.trim().isEmpty()) {
            Field title = item.getClass().getField("title");
            title.set(item, label);
        }

        // Normally the source hook has already supplied the custom Drawable, and the official
        // cache entry contains Trebuchet-generated themed data. If this ROM bypasses that method
        // or the source hook cannot resolve its profile key, retain the previously working icon
        // replacement as a colour-only fallback rather than losing the custom icon altogether.
        String iconFile = preferences.getString("icon:" + key, null);
        if (iconFile != null && !iconFile.isEmpty() && !mNativeIconOverrides.contains(key)) {
            Object bitmapInfo = getFallbackBitmapInfo(iconFile, iconCache, user);
            if (bitmapInfo != null) {
                item.getClass().getField("bitmap").set(item, bitmapInfo);
            }
        }
    }

    private Object getFallbackBitmapInfo(String fileName, Object iconCache, UserHandle user)
            throws Exception {
        String cacheKey = user.hashCode() + ":" + fileName;
        Object cached = mFallbackBitmapInfoCache.get(cacheKey);
        if (cached != null) {
            return cached;
        }

        Bitmap bitmap;
        try (ParcelFileDescriptor descriptor = openRemoteFile(fileName)) {
            bitmap = BitmapFactory.decodeFileDescriptor(descriptor.getFileDescriptor());
        }
        if (bitmap == null) {
            log(Log.WARN, TAG, "Unable to decode fallback custom icon file " + fileName);
            return null;
        }

        Context context = getLauncherContext(iconCache);
        Class<?> launcherIconsClass = Class.forName(
                "com.android.launcher3.icons.LauncherIcons", true, mTargetClassLoader);
        Class<?> iconOptionsClass = Class.forName(
                "com.android.launcher3.icons.BaseIconFactory$IconOptions",
                false, mTargetClassLoader);
        Object factory = launcherIconsClass.getMethod("obtain", Context.class)
                .invoke(null, context);

        Object bitmapInfo;
        try {
            Object options = iconOptionsClass.getConstructor().newInstance();
            iconOptionsClass.getMethod("setUser", UserHandle.class).invoke(options, user);
            iconOptionsClass.getMethod("setWrapNonAdaptiveIcon", boolean.class)
                    .invoke(options, false);
            Drawable source = buildCustomAdaptiveIconDrawable(context, bitmap);
            bitmapInfo = launcherIconsClass.getMethod(
                    "createBadgedIconBitmap", Drawable.class, iconOptionsClass)
                    .invoke(factory, source, options);
        } finally {
            launcherIconsClass.getMethod("close").invoke(factory);
        }

        Object previous = mFallbackBitmapInfoCache.putIfAbsent(cacheKey, bitmapInfo);
        return previous != null ? previous : bitmapInfo;
    }

    /**
     * Returns the selected custom image as an APK-style adaptive icon. This Drawable is
     * passed into LauncherActivityCachingLogic's normal BaseIconFactory conversion.
     */
    private Drawable getCustomIconDrawable(Object iconLoadRequest, ComponentInfo componentInfo)
            throws Exception {
        SharedPreferences preferences = mPreferences;
        if (preferences == null || componentInfo == null
                || componentInfo.applicationInfo == null
                || componentInfo.packageName == null
                || componentInfo.name == null) {
            return null;
        }

        UserHandle user = UserHandle.getUserHandleForUid(componentInfo.applicationInfo.uid);
        mObservedUsers.put(user.hashCode(), user);
        ComponentName component = new ComponentName(componentInfo.packageName, componentInfo.name);
        String key = user.hashCode() + ":" + component.flattenToString();
        String iconFile = preferences.getString("icon:" + key, null);
        if (iconFile == null || iconFile.isEmpty()) {
            return null;
        }

        Bitmap bitmap;
        try (ParcelFileDescriptor descriptor = openRemoteFile(iconFile)) {
            bitmap = BitmapFactory.decodeFileDescriptor(descriptor.getFileDescriptor());
        }
        if (bitmap == null) {
            log(Log.WARN, TAG, "Unable to decode remote icon file " + iconFile);
            return null;
        }

        Context context = getIconLoadRequestContext(iconLoadRequest);
        Drawable replacement = buildCustomAdaptiveIconDrawable(context, bitmap);
        if (mNativeIconOverrides.add(key)) {
            log(Log.INFO, TAG, "Custom APK icon supplied to IconLoadRequest for " + key);
        }
        return replacement;
    }

    /**
     * Builds a real AdaptiveIconDrawable with both colour and monochrome layers. The launcher
     * factory sees the same drawable shape it would receive from an APK's adaptive icon resource.
     */
    private Drawable buildCustomAdaptiveIconDrawable(Context context, Bitmap bitmap)
            throws Exception {
        Resources resources = context.getResources();
        Drawable colorLayer = new BitmapDrawable(resources, bitmap);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return colorLayer;
        }

        Drawable background = new ColorDrawable(Color.TRANSPARENT);
        Class<?> monoFactoryClass = Class.forName(
                "com.android.launcher3.icons.MonochromeIconFactory", true, mTargetClassLoader);
        Constructor<?> monoConstructor = monoFactoryClass.getDeclaredConstructor(int.class);
        monoConstructor.setAccessible(true);

        int monoSize = Math.max(1, Math.min(512,
                Math.max(bitmap.getWidth(), bitmap.getHeight())));
        Object monoFactory = monoConstructor.newInstance(monoSize);

        AdaptiveIconDrawable maskSource = new AdaptiveIconDrawable(
                new ColorDrawable(Color.TRANSPARENT),
                new BitmapDrawable(resources, bitmap));
        monoFactoryClass.getMethod("wrap", AdaptiveIconDrawable.class)
                .invoke(monoFactory, maskSource);

        return new AdaptiveIconDrawable(background, colorLayer, (Drawable) monoFactory);
    }

    private Context getIconLoadRequestContext(Object request) throws Exception {
        for (Class<?> type = request.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field contextField = type.getDeclaredField("context");
                contextField.setAccessible(true);
                Context context = (Context) contextField.get(request);
                if (context != null) {
                    Context appContext = context.getApplicationContext();
                    return appContext != null ? appContext : context;
                }
            } catch (NoSuchFieldException ignored) {
                // Continue up the IconLoadRequest class hierarchy.
            }
        }
        throw new NoSuchFieldException("Unable to locate IconLoadRequest context");
    }

    private Context getLauncherContext(Object iconCache) throws Exception {
        for (Class<?> type = iconCache.getClass(); type != null; type = type.getSuperclass()) {
            try {
                Field contextField = type.getDeclaredField("context");
                contextField.setAccessible(true);
                Context context = (Context) contextField.get(iconCache);
                if (context != null) {
                    return context.getApplicationContext();
                }
            } catch (NoSuchFieldException ignored) {
                // Continue up the Launcher3 icon-cache superclass chain.
            }
        }
        throw new NoSuchFieldException("Unable to locate Launcher3 IconCache context");
    }

    private void onOverrideChanged(String key) {
        if (key == null) {
            return;
        }

        String[] parts = key.split(":", 3);
        if (parts.length != 3 || !("label".equals(parts[0]) || "icon".equals(parts[0]))) {
            return;
        }

        try {
            int userHash = Integer.parseInt(parts[1]);
            ComponentName component = ComponentName.unflattenFromString(parts[2]);
            if (component == null) {
                return;
            }
            if ("icon".equals(parts[0])) {
                String base = userHash + ":" + component.flattenToString();
                mNativeIconOverrides.remove(base);
                mFallbackBitmapInfoCache.clear();
            }
            refreshPackage(component.getPackageName(), userHash);
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Unable to refresh changed icon override", error);
        }
    }

    private void refreshPackage(String packageName, int userHash) throws Exception {
        ClassLoader classLoader = mTargetClassLoader;
        Object iconCache = mIconCacheInstance;
        if (classLoader == null || iconCache == null) {
            return;
        }

        Context context = getLauncherContext(iconCache);

        Class<?> appStateClass = Class.forName(
                "com.android.launcher3.LauncherAppState", true, classLoader);
        Object appState = appStateClass.getMethod(
                "getInstance", android.content.Context.class).invoke(null, context);
        Object model = appStateClass.getMethod("getModel").invoke(appState);

        UserHandle user = mObservedUsers.get(userHash);
        if (user == null) {
            LauncherApps launcherApps = context.getSystemService(LauncherApps.class);
            if (launcherApps != null) {
                for (UserHandle profile : launcherApps.getProfiles()) {
                    if (profile.hashCode() == userHash) {
                        user = profile;
                        mObservedUsers.put(userHash, profile);
                        break;
                    }
                }
            }
        }
        if (user == null) {
            throw new IllegalStateException("Unable to resolve launcher profile for icon refresh");
        }

        HashSet<String> packages = new HashSet<>();
        packages.add(packageName);

        Class<?> modelClass = Class.forName(
                "com.android.launcher3.LauncherModel", true, classLoader);
        modelClass.getMethod("onPackageIconsUpdated", HashSet.class, UserHandle.class)
                .invoke(model, packages, user);
    }
}
