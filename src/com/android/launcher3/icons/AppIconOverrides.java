/*
 * Copyright (C) 2026 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.launcher3.icons;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.UserHandle;
import android.text.TextUtils;
import android.util.Log;

import com.android.launcher3.LauncherSettings;
import com.android.launcher3.model.data.ItemInfoWithIcon;

import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists and applies user-selected labels and icons for individual launcher activities.
 *
 * Overrides are launcher-local: they do not modify the installed application or its package.
 */
public final class AppIconOverrides {

    private static final String TAG = "AppIconOverrides";
    private static final String PREFS_NAME = "app_icon_overrides";
    private static final String LABEL_PREFIX = "label:";
    private static final String ICON_PREFIX = "icon:";
    private static final int MAX_ICON_DIMENSION = 512;

    private static final Map<String, BitmapInfo> ICON_CACHE = new ConcurrentHashMap<>();
    private static final java.util.Set<String> RESTORE_LOGGED =
            ConcurrentHashMap.newKeySet();

    private AppIconOverrides() {}

    // Keep the original component-level key for compatibility with existing saved settings.
    private static String componentKey(ComponentName component, UserHandle user) {
        return user.getIdentifier() + ":" + component.flattenToString();
    }

    // Also persist a package-level key so aliases or activity-component changes do not make a
    // previously selected app appearance disappear after LauncherApps rebuilds the model.
    private static String packageKey(ComponentName component, UserHandle user) {
        return user.getIdentifier() + ":" + component.getPackageName();
    }

    private static String labelKey(ComponentName component, UserHandle user) {
        return LABEL_PREFIX + componentKey(component, user);
    }

    private static String packageLabelKey(ComponentName component, UserHandle user) {
        return LABEL_PREFIX + packageKey(component, user);
    }

    private static String iconKey(ComponentName component, UserHandle user) {
        return ICON_PREFIX + componentKey(component, user);
    }

    private static String packageIconKey(ComponentName component, UserHandle user) {
        return ICON_PREFIX + packageKey(component, user);
    }

    private static String iconCacheKey(ComponentName component, UserHandle user, String uri) {
        return packageKey(component, user) + ":" + uri;
    }

    public static String getLabel(Context context, ComponentName component, UserHandle user,
            String fallback) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String value = prefs.getString(packageLabelKey(component, user), null);
        if (value == null) value = prefs.getString(labelKey(component, user), null);
        return value == null ? fallback : value;
    }

    public static void setLabel(Context context, ComponentName component, UserHandle user,
            String label) {
        SharedPreferences.Editor editor = context.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE).edit();
        String value = label == null ? "" : label.trim();
        if (value.isEmpty()) {
            editor.remove(labelKey(component, user));
            editor.remove(packageLabelKey(component, user));
        } else {
            editor.putString(labelKey(component, user), value);
            editor.putString(packageLabelKey(component, user), value);
        }
        if (!editor.commit()) {
            Log.e(TAG, "Failed to persist custom app label");
        } else {
            Log.i(TAG, "Saved custom label: package=" + component.getPackageName()
                    + ", component=" + component.flattenToString()
                    + ", user=" + user.getIdentifier()
                    + ", contextPackage=" + context.getPackageName());
        }
    }

    /**
     * Stores a persistable document URI. The caller must launch ACTION_OPEN_DOCUMENT and pass
     * the returned grant flags.
     */
    public static boolean setIconUri(Context context, ComponentName component, UserHandle user,
            Uri uri, int grantFlags) {
        if (uri == null) return false;
        int readFlags = grantFlags & Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (readFlags == 0) return false;
        try {
            context.getContentResolver().takePersistableUriPermission(uri, readFlags);
        } catch (SecurityException e) {
            Log.w(TAG, "Unable to persist custom icon permission", e);
            return false;
        }
        return storeIconUri(context, component, user, uri);
    }

    public static boolean setBuiltInIcon(Context context, ComponentName component, UserHandle user,
            int drawableResId) {
        try {
            String name = context.getResources().getResourceEntryName(drawableResId);
            Uri uri = new Uri.Builder().scheme("android.resource")
                    .authority(context.getPackageName())
                    .appendPath("drawable").appendPath(name).build();
            return storeIconUri(context, component, user, uri);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to store built-in icon", e);
            return false;
        }
    }

    private static boolean storeIconUri(Context context, ComponentName component, UserHandle user,
            Uri uri) {
        SharedPreferences prefs = context.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE);
        String oldUri = prefs.getString(packageIconKey(component, user), null);
        if (oldUri == null) oldUri = prefs.getString(iconKey(component, user), null);
        if (!prefs.edit()
                .putString(iconKey(component, user), uri.toString())
                .putString(packageIconKey(component, user), uri.toString())
                .commit()) {
            Log.e(TAG, "Failed to persist custom app icon");
            return false;
        }
        if (oldUri != null && !oldUri.equals(uri.toString())) {
            ICON_CACHE.remove(iconCacheKey(component, user, oldUri));
            ICON_CACHE.remove(componentKey(component, user) + ":" + oldUri);
            try {
                context.getContentResolver().releasePersistableUriPermission(
                        Uri.parse(oldUri), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) { }
        }
        Log.i(TAG, "Saved custom icon: package=" + component.getPackageName()
                + ", component=" + component.flattenToString()
                + ", user=" + user.getIdentifier()
                + ", contextPackage=" + context.getPackageName());
        return true;
    }

    public static void reset(Context context, ComponentName component, UserHandle user) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String oldUri = prefs.getString(packageIconKey(component, user), null);
        if (oldUri == null) oldUri = prefs.getString(iconKey(component, user), null);
        if (!prefs.edit()
                .remove(labelKey(component, user))
                .remove(packageLabelKey(component, user))
                .remove(iconKey(component, user))
                .remove(packageIconKey(component, user))
                .commit()) {
            Log.e(TAG, "Failed to reset custom app appearance");
            return;
        }
        if (oldUri != null) {
            ICON_CACHE.remove(iconCacheKey(component, user, oldUri));
            ICON_CACHE.remove(componentKey(component, user) + ":" + oldUri);
            try {
                context.getContentResolver().releasePersistableUriPermission(
                        Uri.parse(oldUri), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // The provider may already have revoked the grant.
            }
        }
    }

    /** Applies the saved override after Launcher3 has populated the normal cache entry. */
    public static void apply(Context context, ItemInfoWithIcon item) {
        if (item == null
                || item.itemType != LauncherSettings.Favorites.ITEM_TYPE_APPLICATION) {
            return;
        }

        ComponentName component = item.getTargetComponent();
        if (component == null || item.user == null) return;

        SharedPreferences prefs =
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String label = prefs.getString(packageLabelKey(component, item.user), null);
        if (label == null) label = prefs.getString(labelKey(component, item.user), null);
        String uriString = prefs.getString(packageIconKey(component, item.user), null);
        if (uriString == null) uriString = prefs.getString(iconKey(component, item.user), null);
        if (!TextUtils.isEmpty(label)) {
            item.title = label;
            try {
                CharSequence badged = context.getPackageManager()
                        .getUserBadgedLabel(label, item.user);
                item.contentDescription = badged;
            } catch (RuntimeException e) {
                item.contentDescription = label;
            }
        }

        if (RESTORE_LOGGED.add(componentKey(component, item.user))) {
            Log.i(TAG, "Restore lookup: package=" + component.getPackageName()
                    + ", component=" + component.flattenToString()
                    + ", user=" + item.user.getIdentifier()
                    + ", labelFound=" + !TextUtils.isEmpty(label)
                    + ", iconFound=" + !TextUtils.isEmpty(uriString)
                    + ", contextPackage=" + context.getPackageName());
        }
        if (TextUtils.isEmpty(uriString)) return;

        String cacheKey = iconCacheKey(component, item.user, uriString);
        BitmapInfo cached = ICON_CACHE.get(cacheKey);
        if (cached != null) {
            item.bitmap = cached;
            return;
        }

        Bitmap bitmap = decodeIcon(context, Uri.parse(uriString));
        if (bitmap == null) return;

        try (LauncherIcons iconFactory = LauncherIcons.obtain(context)) {
            // Keep the user's image as-is for normal display. In particular, do not wrap it in
            // BaseIconFactory's default white adaptive-icon background.
            BaseIconFactory.IconOptions options =
                    new BaseIconFactory.IconOptions()
                            .setUser(item.user)
                            .setWrapNonAdaptiveIcon(false);
            BitmapDrawable source = new BitmapDrawable(context.getResources(), bitmap);
            BitmapInfo icon = iconFactory.createBadgedIconBitmap(source, options);

            // Build only the monochrome theme layer from a transparent adaptive-icon wrapper.
            // The wrapper is temporary: it is never used as the regular displayed bitmap, so it
            // cannot add a white circular background or crop the user's original icon.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && iconFactory.getThemeController() != null) {
                AdaptiveIconDrawable themeSource = new AdaptiveIconDrawable(
                        null, new BitmapDrawable(context.getResources(), bitmap));
                var themeController = iconFactory.getThemeController();
                var themedBitmap = themeController.createThemedBitmap(
                        themeSource, icon, iconFactory, null);
                icon = new BitmapInfo(
                        icon.icon,
                        icon.color,
                        icon.getFlags(),
                        icon.getDefaultIconShape(),
                        themedBitmap,
                        icon.getBadgeInfo(),
                        icon.getDelegateFactory(),
                        themeController.getBadgeProvider());
            }
            ICON_CACHE.put(cacheKey, icon);
            item.bitmap = icon;
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to create custom launcher icon", e);
        }
    }

    private static Bitmap decodeIcon(Context context, Uri uri) {
        if ("android.resource".equals(uri.getScheme())
                && context.getPackageName().equals(uri.getAuthority())) {
            try {
                java.util.List<String> segments = uri.getPathSegments();
                if (segments.size() != 2) return null;
                int id = context.getResources().getIdentifier(
                        segments.get(1), segments.get(0), context.getPackageName());
                if (id == 0) return null;
                android.graphics.drawable.Drawable drawable = context.getDrawable(id);
                if (drawable == null) return null;
                int width = drawable.getIntrinsicWidth() > 0
                        ? Math.min(drawable.getIntrinsicWidth(), MAX_ICON_DIMENSION) : 192;
                int height = drawable.getIntrinsicHeight() > 0
                        ? Math.min(drawable.getIntrinsicHeight(), MAX_ICON_DIMENSION) : 192;
                Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
                android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
                drawable.setBounds(0, 0, width, height);
                drawable.draw(canvas);
                return bitmap;
            } catch (RuntimeException e) {
                Log.w(TAG, "Unable to decode built-in icon", e);
                return null;
            }
        }
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
            if (stream == null) return null;
            BitmapFactory.decodeStream(stream, null, bounds);
        } catch (Exception e) {
            Log.w(TAG, "Unable to read custom icon bounds", e);
            return null;
        }

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sampleSize = 1;
        while (Math.max(bounds.outWidth / sampleSize, bounds.outHeight / sampleSize)
                > MAX_ICON_DIMENSION) {
            sampleSize *= 2;
        }

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        try (InputStream stream = context.getContentResolver().openInputStream(uri)) {
            return stream == null ? null : BitmapFactory.decodeStream(stream, null, options);
        } catch (Exception e) {
            Log.w(TAG, "Unable to decode custom icon", e);
            return null;
        }
    }
}
