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
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

        // The edit-menu hook does not depend on remote preferences or icon replacement.
        // Install it first so an unrelated icon-hook failure cannot disable the menu.
        try {
            installLongPressEditMenuHooks(mTargetClassLoader);
            log(Log.INFO, TAG, "Long-press Edit Name hook installed");
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to initialize long-press Edit Name hook", error);
        }

        if ((getFrameworkProperties() & PROP_CAP_REMOTE) == 0) {
            log(Log.WARN, TAG, "LSPosed Remote API is unavailable; icon override hooks are skipped");
            return;
        }

        try {
            mPreferences = getRemotePreferences(PREFS_GROUP);
            mPreferences.registerOnSharedPreferenceChangeListener(mPreferenceListener);
        } catch (Throwable error) {
            log(Log.ERROR, TAG, "Unable to initialize icon override preferences", error);
            return;
        }

        try {
            installIconCacheHook(mTargetClassLoader);
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Unable to initialize icon cache hook", error);
        }

        try {
            installIconSourceHook(mTargetClassLoader);
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Unable to initialize icon source hook", error);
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

    private final Map<Object, LegacyEditShortcutMarker> mLegacyEditMarkers =
            Collections.synchronizedMap(new WeakHashMap<>());

    private void installLongPressEditMenuHooks(ClassLoader classLoader) throws Exception {
        Class<?> popupContainerClass = Class.forName(
                "com.android.launcher3.popup.PopupContainer", false, classLoader);
        Class<?> popupContainerWithArrowClass = Class.forName(
                "com.android.launcher3.popup.PopupContainerWithArrow", false, classLoader);

        boolean rendererInstalled = false;
        try {
            installComposeEditMenuHook(classLoader, popupContainerClass,
                    popupContainerWithArrowClass);
            rendererInstalled = true;
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Compose popup hook is unavailable", error);
        }

        try {
            installLegacyEditMenuHooks(classLoader, popupContainerClass,
                    popupContainerWithArrowClass);
            rendererInstalled = true;
        } catch (Throwable error) {
            log(Log.WARN, TAG, "Legacy popup hook is unavailable", error);
        }

        if (!rendererInstalled) {
            throw new IllegalStateException("No supported app-icon popup renderer could be hooked");
        }
    }

    private int resolveEditIconResId(Context context) {
        Resources resources = context.getResources();
        int resourceId = resources.getIdentifier(
                "gm_edit_24", "drawable", context.getPackageName());
        return resourceId != 0 ? resourceId : android.R.drawable.ic_menu_edit;
    }

    private int resolveEditLabelResId(Context context) {
        Resources resources = context.getResources();
        int systemEditLabel = resources.getIdentifier(
                "whichEditApplicationLabel", "string", "android");
        if (systemEditLabel != 0) {
            return systemEditLabel;
        }

        int launcherFallback = resources.getIdentifier(
                "folder_hint_text", "string", context.getPackageName());
        if (launcherFallback == 0) {
            throw new Resources.NotFoundException("Edit menu label is unavailable");
        }
        return launcherFallback;
    }

    private void installComposeEditMenuHook(
            ClassLoader classLoader,
            Class<?> popupContainerClass,
            Class<?> popupContainerWithArrowClass) throws Exception {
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

        Method composeMethod = popupContainerWithArrowClass.getDeclaredMethod(
                "showComposePopup", List.class, int.class);
        hook(composeMethod)
                .setId("trebuchet-edit-shortcut-compose-input")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object[] patchedArgs = null;
                    try {
                        Object popup = chain.getThisObject();
                        Context popupContext = ((View) popup).getContext();
                        int iconResId = resolveEditIconResId(popupContext);
                        int labelResId = resolveEditLabelResId(popupContext);
                        List<?> current = (List<?>) chain.getArg(0);
                        ArrayList<Object> updated = new ArrayList<>(
                                current == null ? Collections.emptyList() : current);
                        updated.add(0, createComposeEditItem(
                                popup, popupContainerClass, popupItemConstructor,
                                function0Class, fixedCategory, classLoader,
                                iconResId, labelResId));
                        patchedArgs = new Object[] {updated, chain.getArg(1)};
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to add Edit Name to Compose popup", error);
                    }
                    return patchedArgs == null ? chain.proceed() : chain.proceed(patchedArgs);
                });
    }

    private void installLegacyEditMenuHooks(
            ClassLoader classLoader,
            Class<?> popupContainerClass,
            Class<?> popupContainerWithArrowClass) throws Exception {
        Class<?> shortcutClass = Class.forName(
                "com.android.launcher3.popup.SystemShortcut", false, classLoader);
        Class<?> addToHomeClass = Class.forName(
                "com.android.launcher3.popup.SystemShortcut$AddToHomeScreen",
                false, classLoader);
        Class<?> activityContextClass = Class.forName(
                "com.android.launcher3.views.ActivityContext", false, classLoader);
        Class<?> itemInfoClass = Class.forName(
                "com.android.launcher3.model.data.ItemInfo", false, classLoader);

        Constructor<?> addToHomeConstructor = addToHomeClass.getConstructor(
                activityContextClass, itemInfoClass, View.class);
        Method dismissMethod = shortcutClass.getDeclaredMethod("dismissTaskMenuView");
        dismissMethod.setAccessible(true);

        Method setIconAndLabelMethod = shortcutClass.getDeclaredMethod(
                "setIconAndLabelFor", View.class, TextView.class);
        hook(setIconAndLabelMethod)
                .setId("trebuchet-edit-shortcut-legacy-label")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    LegacyEditShortcutMarker marker = getMarkedEditShortcut(chain.getThisObject());
                    if (marker == null) return chain.proceed();
                    ((View) chain.getArg(0)).setBackgroundResource(marker.iconResId);
                    ((TextView) chain.getArg(1)).setText(marker.labelResId);
                    return null;
                });

        Method setIconOnlyMethod = shortcutClass.getDeclaredMethod(
                "setIconAndContentDescriptionFor", ImageView.class);
        hook(setIconOnlyMethod)
                .setId("trebuchet-edit-shortcut-legacy-icon")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    LegacyEditShortcutMarker marker = getMarkedEditShortcut(chain.getThisObject());
                    if (marker == null) return chain.proceed();
                    ImageView icon = (ImageView) chain.getArg(0);
                    icon.setImageResource(marker.iconResId);
                    icon.setContentDescription(marker.context.getText(marker.labelResId));
                    return null;
                });

        Method legacyClickMethod = addToHomeClass.getDeclaredMethod("onClick", View.class);
        hook(legacyClickMethod)
                .setId("trebuchet-edit-shortcut-legacy-click")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    LegacyEditShortcutMarker marker = getMarkedEditShortcut(chain.getThisObject());
                    if (marker == null) return chain.proceed();

                    try {
                        dismissMethod.invoke(chain.getThisObject());
                    } catch (Throwable ignored) {
                        closePopupFromRow((View) chain.getArg(0));
                    }

                    try {
                        PopupIdentity identity = getPopupIdentity(
                                marker.popup, popupContainerClass);
                        if (identity != null) launchModuleEditor(identity);
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to resolve app for legacy Edit Name action", error);
                    }
                    return null;
                });

        Method legacyMethod = popupContainerWithArrowClass.getDeclaredMethod(
                "populateAndShowRows", int.class, List.class);
        hook(legacyMethod)
                .setId("trebuchet-edit-shortcut-view-input")
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object[] patchedArgs = null;
                    try {
                        Object popup = chain.getThisObject();
                        Object itemInfo = popupContainerClass.getMethod("getItemInfo").invoke(popup);
                        View originalView = (View) popupContainerClass.getMethod(
                                "getOriginalView").invoke(popup);
                        if (itemInfo != null && originalView != null) {
                            Object activityContext = activityContextClass.getMethod(
                                    "lookupContext", Context.class)
                                    .invoke(null, originalView.getContext());
                            Object editShortcut = addToHomeConstructor.newInstance(
                                    activityContext, itemInfo, originalView);
                            Context popupContext = originalView.getContext();
                            int iconResId = resolveEditIconResId(popupContext);
                            int labelResId = resolveEditLabelResId(popupContext);
                            LegacyEditShortcutMarker marker = new LegacyEditShortcutMarker(
                                    popup, popupContext, iconResId, labelResId);
                            synchronized (mLegacyEditMarkers) {
                                mLegacyEditMarkers.put(editShortcut, marker);
                            }

                            List<?> current = (List<?>) chain.getArg(1);
                            ArrayList<Object> updated = new ArrayList<>(
                                    current == null ? Collections.emptyList() : current);
                            updated.add(0, editShortcut);
                            patchedArgs = new Object[] {chain.getArg(0), updated};
                        }
                    } catch (Throwable error) {
                        log(Log.WARN, TAG, "Unable to add Edit Name to legacy popup", error);
                    }
                    return patchedArgs == null ? chain.proceed() : chain.proceed(patchedArgs);
                });
    }

    private LegacyEditShortcutMarker getMarkedEditShortcut(Object shortcut) {
        synchronized (mLegacyEditMarkers) {
            return mLegacyEditMarkers.get(shortcut);
        }
    }

    private Object createComposeEditItem(
            Object popup,
            Class<?> popupContainerClass,
            Constructor<?> popupItemConstructor,
            Class<?> function0Class,
            Object fixedCategory,
            ClassLoader classLoader,
            int iconResId,
            int labelResId) throws Exception {
        Object action = Proxy.newProxyInstance(
                classLoader,
                new Class<?>[] {function0Class},
                (proxy, method, args) -> {
                    if ("invoke".equals(method.getName())) {
                        try {
                            PopupIdentity identity = getPopupIdentity(popup, popupContainerClass);
                            if (identity != null) launchModuleEditor(identity);
                        } catch (Throwable error) {
                            log(Log.WARN, TAG, "Unable to resolve app for Edit Name action", error);
                        }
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
                iconResId, labelResId, action, fixedCategory);
    }

    private static final class LegacyEditShortcutMarker {
        final Object popup;
        final Context context;
        final int iconResId;
        final int labelResId;

        LegacyEditShortcutMarker(
                Object popup, Context context, int iconResId, int labelResId) {
            this.popup = popup;
            this.context = context;
            this.iconResId = iconResId;
            this.labelResId = labelResId;
        }
    }

    private PopupIdentity getPopupIdentity(
            Object popup, Class<?> popupContainerClass) throws Exception {
        Object itemInfo = popupContainerClass.getMethod("getItemInfo").invoke(popup);
        View originalView = (View) popupContainerClass.getMethod(
                "getOriginalView").invoke(popup);
        return getIconIdentity(itemInfo, originalView);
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

        return new PopupIdentity(
                (ComponentName) componentObject,
                (UserHandle) userObject,
                context);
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

        PopupIdentity(ComponentName component, UserHandle user, Context context) {
            this.component = component;
            this.user = user;
            this.context = context;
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
            // Cached launcher entries can bypass IconLoadRequest entirely. Mirror the
            // platform's AppIconOverrides path so these fallback BitmapInfo objects also
            // contain the active wallpaper-themed bitmap instead of colour-only data.
            bitmapInfo = attachThemedBitmap(bitmapInfo, factory, bitmap, context);
        } finally {
            launcherIconsClass.getMethod("close").invoke(factory);
        }

        Object previous = mFallbackBitmapInfoCache.putIfAbsent(cacheKey, bitmapInfo);
        return previous != null ? previous : bitmapInfo;
    }

    /**
     * Matches Launcher3's own AppIconOverrides implementation. This is deliberately
     * applied to the fallback cache path only; normal IconLoadRequest replacement remains
     * untouched. If theme generation is unavailable, preserve the already-built colour icon.
     */
    private Object attachThemedBitmap(
            Object bitmapInfo, Object factory, Bitmap bitmap, Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return bitmapInfo;
        }

        try {
            Object themeController = factory.getClass()
                    .getMethod("getThemeController").invoke(factory);
            if (themeController == null) {
                return bitmapInfo;
            }

            // Use the same adaptive icon as the normal source hook, including the
            // extracted monochrome foreground mask. Otherwise cached icons would keep
            // the original solid image background in themed mode.
            Drawable themeDrawable = buildCustomAdaptiveIconDrawable(context, bitmap);
            if (!(themeDrawable instanceof AdaptiveIconDrawable)) {
                return bitmapInfo;
            }
            AdaptiveIconDrawable themeSource = (AdaptiveIconDrawable) themeDrawable;

            Method createThemedBitmap = null;
            for (Method method : themeController.getClass().getMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if ("createThemedBitmap".equals(method.getName())
                        && types.length == 4
                        && types[0].isAssignableFrom(themeSource.getClass())
                        && types[1].isInstance(bitmapInfo)
                        && types[2].isInstance(factory)
                        && !types[3].isPrimitive()) {
                    createThemedBitmap = method;
                    break;
                }
            }
            if (createThemedBitmap == null) {
                throw new NoSuchMethodException("ThemeController.createThemedBitmap");
            }

            Object themedBitmap = createThemedBitmap.invoke(
                    themeController, themeSource, bitmapInfo, factory, null);

            Class<?> infoClass = bitmapInfo.getClass();
            Object icon = infoClass.getField("icon").get(bitmapInfo);
            Object color = infoClass.getField("color").get(bitmapInfo);
            Object flags = infoClass.getMethod("getFlags").invoke(bitmapInfo);
            Object defaultIconShape = infoClass.getMethod("getDefaultIconShape")
                    .invoke(bitmapInfo);
            Object badgeInfo = infoClass.getMethod("getBadgeInfo").invoke(bitmapInfo);
            Object delegateFactory = infoClass.getMethod("getDelegateFactory")
                    .invoke(bitmapInfo);
            Object badgeProvider = themeController.getClass()
                    .getMethod("getBadgeProvider").invoke(themeController);

            Object[] args = {
                    icon, color, flags, defaultIconShape, themedBitmap,
                    badgeInfo, delegateFactory, badgeProvider
            };
            for (Constructor<?> constructor : infoClass.getDeclaredConstructors()) {
                Class<?>[] types = constructor.getParameterTypes();
                if (types.length != args.length) continue;

                boolean compatible = true;
                for (int i = 0; i < types.length; i++) {
                    if (!canPassArgument(types[i], args[i])) {
                        compatible = false;
                        break;
                    }
                }
                if (compatible) {
                    constructor.setAccessible(true);
                    return constructor.newInstance(args);
                }
            }
            throw new NoSuchMethodException("BitmapInfo constructor with themed bitmap");
        } catch (Throwable error) {
            log(Log.WARN, TAG,
                    "Unable to create fallback themed bitmap; keeping custom colour icon", error);
            return bitmapInfo;
        }
    }

    private boolean canPassArgument(Class<?> parameterType, Object value) {
        if (value == null) return !parameterType.isPrimitive();
        if (!parameterType.isPrimitive()) return parameterType.isInstance(value);
        return (parameterType == int.class && value instanceof Integer)
                || (parameterType == long.class && value instanceof Long)
                || (parameterType == boolean.class && value instanceof Boolean)
                || (parameterType == float.class && value instanceof Float)
                || (parameterType == double.class && value instanceof Double)
                || (parameterType == byte.class && value instanceof Byte)
                || (parameterType == short.class && value instanceof Short)
                || (parameterType == char.class && value instanceof Character);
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
        Drawable monochromeLayer = buildMonochromeLayer(resources, bitmap);
        return new AdaptiveIconDrawable(background, colorLayer, monochromeLayer);
    }

    /**
     * Builds the themed foreground from the artwork only. For transparent PNGs, the supplied
     * alpha channel is authoritative. For opaque images, estimate the background from the outer
     * border and remove pixels matching that colour, retaining a soft alpha transition at edges.
     *
     * The original bitmap remains the normal colour layer; this mask is used only by Android's
     * themed-icon pipeline, so the wallpaper-derived system background replaces the source
     * image's black/yellow/white/etc. background.
     */
    private Drawable buildMonochromeLayer(Resources resources, Bitmap bitmap) {
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        int pixelCount = width * height;
        int[] sourcePixels = new int[pixelCount];
        bitmap.getPixels(sourcePixels, 0, width, 0, 0, width, height);

        int edgeBand = Math.max(1, Math.min(6, Math.min(width, height) / 24));
        int edgePixelCount = 0;
        int transparentEdgePixels = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x < edgeBand || x >= width - edgeBand
                        || y < edgeBand || y >= height - edgeBand) {
                    edgePixelCount++;
                    if (Color.alpha(sourcePixels[y * width + x]) <= 16) {
                        transparentEdgePixels++;
                    }
                }
            }
        }

        // Transparent source artwork already carries an exact foreground mask.
        if (edgePixelCount > 0
                && transparentEdgePixels >= Math.max(1, Math.round(edgePixelCount * 0.60f))) {
            return createWhiteAlphaMask(resources, sourcePixels, width, height);
        }

        // Select the most common colour on the outer edge, not a per-channel median.
        // This makes the actual largest edge-colour area determine the background key.
        final int channelShift = 4; // 16 levels per channel; 4096 colour buckets.
        final int channelMask = 0x0F;
        int[] edgeHistogram = new int[1 << 12];
        int opaqueEdgePixels = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x < edgeBand || x >= width - edgeBand
                        || y < edgeBand || y >= height - edgeBand) {
                    int pixel = sourcePixels[y * width + x];
                    if (Color.alpha(pixel) <= 16) continue;
                    int key = ((Color.red(pixel) >> channelShift) << 8)
                            | ((Color.green(pixel) >> channelShift) << 4)
                            | (Color.blue(pixel) >> channelShift);
                    edgeHistogram[key]++;
                    opaqueEdgePixels++;
                }
            }
        }
        if (opaqueEdgePixels == 0) {
            return createWhiteAlphaMask(resources, sourcePixels, width, height);
        }

        int dominantKey = 0;
        int dominantCount = 0;
        for (int key = 0; key < edgeHistogram.length; key++) {
            if (edgeHistogram[key] > dominantCount) {
                dominantKey = key;
                dominantCount = edgeHistogram[key];
            }
        }

        // Calculate the exact average RGB of the dominant edge-colour bucket.
        long redSum = 0;
        long greenSum = 0;
        long blueSum = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x < edgeBand || x >= width - edgeBand
                        || y < edgeBand || y >= height - edgeBand) {
                    int pixel = sourcePixels[y * width + x];
                    if (Color.alpha(pixel) <= 16) continue;
                    int key = ((Color.red(pixel) >> channelShift) << 8)
                            | ((Color.green(pixel) >> channelShift) << 4)
                            | (Color.blue(pixel) >> channelShift);
                    if (key == dominantKey) {
                        redSum += Color.red(pixel);
                        greenSum += Color.green(pixel);
                        blueSum += Color.blue(pixel);
                    }
                }
            }
        }
        int backgroundRed = (int) (redSum / dominantCount);
        int backgroundGreen = (int) (greenSum / dominantCount);
        int backgroundBlue = (int) (blueSum / dominantCount);

        // Base the tolerance only on the dominant colour cluster. Colours belonging to
        // other edge artwork must not inflate the tolerance and erase the centre of the icon.
        int[] dominantDistances = new int[dominantCount];
        int distanceCount = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x < edgeBand || x >= width - edgeBand
                        || y < edgeBand || y >= height - edgeBand) {
                    int pixel = sourcePixels[y * width + x];
                    if (Color.alpha(pixel) <= 16) continue;
                    int key = ((Color.red(pixel) >> channelShift) << 8)
                            | ((Color.green(pixel) >> channelShift) << 4)
                            | (Color.blue(pixel) >> channelShift);
                    if (key != dominantKey) continue;
                    int dr = Color.red(pixel) - backgroundRed;
                    int dg = Color.green(pixel) - backgroundGreen;
                    int db = Color.blue(pixel) - backgroundBlue;
                    dominantDistances[distanceCount++] = dr * dr + dg * dg + db * db;
                }
            }
        }
        Arrays.sort(dominantDistances);
        int p90 = dominantDistances[Math.min(distanceCount - 1,
                (int) Math.ceil(distanceCount * 0.90d) - 1)];
        int tolerance = Math.max(20, Math.min(48, (int) Math.sqrt(p90) + 12));
        int toleranceSquared = tolerance * tolerance;

        // Remove only the dominant edge colour connected to the image border.
        // Four-way connectivity prevents diagonal gaps from opening a path through artwork.
        // Transparent pixels are deliberately NOT traversable here: otherwise a transparent
        // hole could connect the border to an identical-coloured detail in the centre.
        boolean[] background = new boolean[pixelCount];
        int[] queue = new int[pixelCount];
        int head = 0;
        int tail = 0;
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                if (x != 0 && x != width - 1 && y != 0 && y != height - 1) continue;
                int index = y * width + x;
                if (isDominantBackgroundPixel(sourcePixels[index],
                        backgroundRed, backgroundGreen, backgroundBlue, toleranceSquared)) {
                    background[index] = true;
                    queue[tail++] = index;
                }
            }
        }

        while (head < tail) {
            int index = queue[head++];
            int x = index % width;
            int y = index / width;

            if (x > 0) {
                int next = index - 1;
                if (!background[next] && isDominantBackgroundPixel(sourcePixels[next],
                        backgroundRed, backgroundGreen, backgroundBlue, toleranceSquared)) {
                    background[next] = true;
                    queue[tail++] = next;
                }
            }
            if (x + 1 < width) {
                int next = index + 1;
                if (!background[next] && isDominantBackgroundPixel(sourcePixels[next],
                        backgroundRed, backgroundGreen, backgroundBlue, toleranceSquared)) {
                    background[next] = true;
                    queue[tail++] = next;
                }
            }
            if (y > 0) {
                int next = index - width;
                if (!background[next] && isDominantBackgroundPixel(sourcePixels[next],
                        backgroundRed, backgroundGreen, backgroundBlue, toleranceSquared)) {
                    background[next] = true;
                    queue[tail++] = next;
                }
            }
            if (y + 1 < height) {
                int next = index + width;
                if (!background[next] && isDominantBackgroundPixel(sourcePixels[next],
                        backgroundRed, backgroundGreen, backgroundBlue, toleranceSquared)) {
                    background[next] = true;
                    queue[tail++] = next;
                }
            }
        }

        int[] monoPixels = new int[pixelCount];
        for (int i = 0; i < pixelCount; i++) {
            int alpha = (background[i] || Color.alpha(sourcePixels[i]) <= 16)
                    ? 0 : Color.alpha(sourcePixels[i]);
            monoPixels[i] = Color.argb(alpha, 255, 255, 255);
        }

        Bitmap mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        mask.setPixels(monoPixels, 0, width, 0, 0, width, height);
        return new BitmapDrawable(resources, mask);
    }

    private boolean isDominantBackgroundPixel(
            int pixel, int red, int green, int blue, int toleranceSquared) {
        if (Color.alpha(pixel) <= 16) return false;
        int dr = Color.red(pixel) - red;
        int dg = Color.green(pixel) - green;
        int db = Color.blue(pixel) - blue;
        return dr * dr + dg * dg + db * db <= toleranceSquared;
    }

    private Drawable createWhiteAlphaMask(
            Resources resources, int[] sourcePixels, int width, int height) {
        int[] maskPixels = new int[sourcePixels.length];
        for (int i = 0; i < sourcePixels.length; i++) {
            maskPixels[i] = Color.argb(Color.alpha(sourcePixels[i]), 255, 255, 255);
        }
        Bitmap mask = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        mask.setPixels(maskPixels, 0, width, 0, 0, width, height);
        return new BitmapDrawable(resources, mask);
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
