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
import android.graphics.Canvas;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.UserHandle;
import android.text.TextUtils;
import android.util.Log;

import com.android.launcher3.LauncherSettings;
import com.android.launcher3.model.data.ItemInfoWithIcon;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Persists and applies user-selected labels and icons for individual launcher activities.
 *
 * Icons are copied into launcher-private storage so restoration never depends on an external
 * document provider or a persisted URI permission remaining available.
 */
public final class AppIconOverrides {

    private static final String TAG = "AppIconOverrides";
    private static final String PREFS_NAME = "app_icon_overrides";
    private static final String LABEL_PREFIX = "label:";
    private static final String ICON_PREFIX = "icon:";
    private static final String LIBRARY_ICONS_KEY = "icon_library_files";
    private static final String LIBRARY_ICON_ORDER_KEY = "icon_library_order";
    private static final String LOCAL_ICON_SCHEME = "launcher-icon";
    private static final int MAX_ICON_DIMENSION = 512;
    private static final long MAX_ICON_FILE_BYTES = 20L * 1024L * 1024L;

    private static final Map<String, BitmapInfo> ICON_CACHE = new ConcurrentHashMap<>();

    private AppIconOverrides() {}

    private static String componentKey(ComponentName component, UserHandle user) {
        return user.getIdentifier() + ":" + component.flattenToString();
    }

    // A library image can be used by several apps. Cache its rendered icon once per user.
    private static String iconCacheKey(UserHandle user, String storedIcon) {
        return user.getIdentifier() + ":" + storedIcon;
    }

    private static String labelKey(ComponentName component, UserHandle user) {
        return LABEL_PREFIX + componentKey(component, user);
    }

    private static String iconKey(ComponentName component, UserHandle user) {
        return ICON_PREFIX + componentKey(component, user);
    }

    public static String getLabel(Context context, ComponentName component, UserHandle user,
            String fallback) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(labelKey(component, user), fallback);
    }

    public static void setLabel(Context context, ComponentName component, UserHandle user,
            String label) {
        SharedPreferences.Editor editor = context.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE).edit();
        String value = label == null ? "" : label.trim();
        if (value.isEmpty()) {
            editor.remove(labelKey(component, user));
        } else {
            editor.putString(labelKey(component, user), value);
        }
        if (!editor.commit()) {
            Log.e(TAG, "Failed to persist custom app label");
        }
    }

    /**
     * Copies the selected image into app-private storage immediately. The temporary URI grant is
     * needed only while this method reads the selected document; no long-lived provider permission
     * is required after the copy finishes.
     */
    public static boolean setIconUri(Context context, ComponentName component, UserHandle user,
            Uri uri) {
        if (uri == null) return false;
        return storeIconUri(context, component, user, uri);
    }

    public static boolean addIconToLibrary(Context context, Uri sourceUri) {
        if (sourceUri == null) return false;
        String fileName = persistIconUri(context, sourceUri);
        if (fileName == null) return false;

        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> files = new HashSet<>(
                prefs.getStringSet(LIBRARY_ICONS_KEY, Collections.emptySet()));
        files.add(fileName);

        List<String> ordered = getLibraryIconFiles(context);
        ordered.remove(fileName);
        ordered.add(0, fileName);

        if (!prefs.edit()
                .putStringSet(LIBRARY_ICONS_KEY, files)
                .putString(LIBRARY_ICON_ORDER_KEY, TextUtils.join("\n", ordered))
                .commit()) {
            File file = getPrivateIconFile(context, fileName);
            if (file != null) file.delete();
            Log.e(TAG, "Failed to add image to private icon library");
            return false;
        }
        Log.i(TAG, "Added image to private icon library: " + fileName);
        return true;
    }

    public static List<String> getLibraryIconFiles(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> files = prefs.getStringSet(LIBRARY_ICONS_KEY, Collections.emptySet());
        List<String> result = new ArrayList<>();

        String storedOrder = prefs.getString(LIBRARY_ICON_ORDER_KEY, null);
        if (!TextUtils.isEmpty(storedOrder)) {
            for (String fileName : storedOrder.split("\\n")) {
                if (files.contains(fileName) && !result.contains(fileName)) {
                    result.add(fileName);
                }
            }
        }

        List<String> remaining = new ArrayList<>(files);
        remaining.removeAll(result);
        Collections.sort(remaining);
        result.addAll(remaining);
        return result;
    }

    public static Bitmap getLibraryIconBitmap(Context context, String fileName) {
        if (!isPrivateIconFileName(fileName)) return null;
        File file = getPrivateIconFile(context, fileName);
        if (file == null || !file.isFile() || file.length() <= 0) return null;
        return decodePrivateIconFile(file, 128);
    }

    public static boolean setIconFromLibrary(Context context, ComponentName component,
            UserHandle user, String fileName) {
        if (!isPrivateIconFileName(fileName)) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        Set<String> library = prefs.getStringSet(LIBRARY_ICONS_KEY, Collections.emptySet());
        File file = getPrivateIconFile(context, fileName);
        if (!library.contains(fileName) || file == null || !file.isFile() || file.length() <= 0) {
            Log.w(TAG, "Requested icon is not available in the private library: " + fileName);
            return false;
        }
        String oldFile = prefs.getString(iconKey(component, user), null);
        if (!prefs.edit().putString(iconKey(component, user), fileName).commit()) {
            Log.e(TAG, "Failed to apply icon from private library");
            return false;
        }
        if (oldFile != null && !oldFile.equals(fileName)) {
            ICON_CACHE.remove(iconCacheKey(user, oldFile));
            deleteStoredIcon(context, oldFile);
        }
                Log.i(TAG, "Applied library icon: package=" + component.getPackageName()
                + ", component=" + component.flattenToString() + ", file=" + fileName);
        return true;
    }

    public static boolean setBuiltInIcon(Context context, ComponentName component, UserHandle user,
            int drawableResId) {
        Bitmap bitmap = null;
        try {
            android.graphics.drawable.Drawable drawable = context.getDrawable(drawableResId);
            if (drawable == null) return false;
            int width = drawable.getIntrinsicWidth() > 0
                    ? Math.min(drawable.getIntrinsicWidth(), MAX_ICON_DIMENSION) : 192;
            int height = drawable.getIntrinsicHeight() > 0
                    ? Math.min(drawable.getIntrinsicHeight(), MAX_ICON_DIMENSION) : 192;
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            drawable.setBounds(0, 0, width, height);
            drawable.draw(canvas);

            String localFileName = persistBitmap(context, bitmap);
            return localFileName != null
                    && storeLocalIconFile(context, component, user, localFileName);
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to store built-in icon", e);
            return false;
        } finally {
            if (bitmap != null) bitmap.recycle();
        }
    }

    private static boolean storeIconUri(Context context, ComponentName component, UserHandle user,
            Uri sourceUri) {
        String localFileName = persistIconUri(context, sourceUri);
        return localFileName != null
                && storeLocalIconFile(context, component, user, localFileName);
    }

    private static boolean storeLocalIconFile(Context context, ComponentName component,
            UserHandle user, String localFileName) {
        SharedPreferences prefs = context.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE);
        String oldUri = prefs.getString(iconKey(component, user), null);

        if (!prefs.edit().putString(iconKey(component, user), localFileName).commit()) {
            deleteStoredIcon(context, localFileName);
            Log.e(TAG, "Failed to persist custom app icon setting");
            return false;
        }

        if (oldUri != null && !oldUri.equals(localFileName)) {
            ICON_CACHE.remove(iconCacheKey(user, oldUri));
            deleteStoredIcon(context, oldUri);
        }
        Log.i(TAG, "Saved custom app icon file: package="
                + component.getPackageName() + ", component=" + component.flattenToString()
                + ", user=" + user.getIdentifier() + ", file=" + localFileName);
        return true;
    }

    public static void reset(Context context, ComponentName component, UserHandle user) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String oldUri = prefs.getString(iconKey(component, user), null);
        if (!prefs.edit()
                .remove(labelKey(component, user))
                .remove(iconKey(component, user))
                .commit()) {
            Log.e(TAG, "Failed to reset custom app appearance");
            return;
        }
        if (oldUri != null) {
            ICON_CACHE.remove(iconCacheKey(user, oldUri));
            deleteStoredIcon(context, oldUri);
        }
    }

    /** Applies the saved override after Launcher3 has populated the normal cache entry. */
    public static void apply(Context context, ItemInfoWithIcon item) {
        try {
            applyInternal(context, item);
        } catch (RuntimeException e) {
            // A bad custom setting must never prevent the normal Launcher3 icon from loading.
            Log.e(TAG, "Custom icon override failed; keeping the default app icon", e);
        }
    }

    private static void applyInternal(Context context, ItemInfoWithIcon item) {
        if (item == null
                || item.itemType != LauncherSettings.Favorites.ITEM_TYPE_APPLICATION) {
            return;
        }

        ComponentName component = item.getTargetComponent();
        if (component == null || item.user == null) return;

        SharedPreferences prefs =
                context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        String label = prefs.getString(labelKey(component, item.user), null);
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

        String storedIcon = prefs.getString(iconKey(component, item.user), null);
        if (TextUtils.isEmpty(storedIcon)) return;

        String cacheKey = iconCacheKey(item.user, storedIcon);
        BitmapInfo cached = ICON_CACHE.get(cacheKey);
        if (cached != null) {
            item.bitmap = cached;
            return;
        }

        Bitmap bitmap = decodeStoredIcon(context, storedIcon);
        if (bitmap == null) {
            Log.e(TAG, "Unable to restore custom icon"
                    + " attempts: package=" + component.getPackageName()
                    + ", component=" + component.flattenToString()
                    + ", user=" + item.user.getIdentifier()
                    + ", storedValue=" + storedIcon);
            return;
        }

        // Migrate existing provider/resource URIs and the previous private-URI format to a
        // plain filename. New settings store only a filename, never a content or custom URI.
        if (!isPrivateIconFileName(storedIcon)) {
            String migratedFileName = persistBitmap(context, bitmap);
            if (migratedFileName != null) {
                if (prefs.edit().putString(iconKey(component, item.user), migratedFileName).commit()) {
                    deleteStoredIcon(context, storedIcon);
                    storedIcon = migratedFileName;
                    cacheKey = iconCacheKey(item.user, storedIcon);
                    Log.i(TAG, "Migrated custom icon to private file: package="
                            + component.getPackageName() + ", component="
                            + component.flattenToString() + ", file=" + migratedFileName);
                } else {
                    deleteStoredIcon(context, migratedFileName);
                    Log.e(TAG, "Unable to save migrated custom icon filename");
                }
            }
        }

        try (LauncherIcons iconFactory = LauncherIcons.obtain(context)) {
            // Keep the user's image as-is for normal display. In particular, do not wrap it in
            // BaseIconFactory's default white adaptive-icon background.
            BaseIconFactory.IconOptions options =
                    new BaseIconFactory.IconOptions()
                            .setUser(item.user)
                            .setWrapNonAdaptiveIcon(false);
            BitmapDrawable source = new BitmapDrawable(context.getResources(), bitmap);
            BitmapInfo icon = iconFactory.createBadgedIconBitmap(source, options);

            // Retain a monochrome layer so custom icons participate in Android themed icons.
            // Use the already normalized launcher bitmap instead of decoding the full source again.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && iconFactory.getThemeController() != null) {
                AdaptiveIconDrawable themeSource = new AdaptiveIconDrawable(
                        null, new BitmapDrawable(context.getResources(), icon.icon));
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

    private static Bitmap decodeStoredIcon(Context context, String storedIcon) {
        if (isPrivateIconFileName(storedIcon)) {
            File file = getPrivateIconFile(context, storedIcon);
            if (file == null || !file.isFile() || file.length() <= 0) return null;
            return decodePrivateIconFile(file);
        }
        // Compatibility path: older builds stored content://, android.resource://, or
        // launcher-icon:// values. They are migrated to a private filename after decoding.
        return decodeIcon(context, Uri.parse(storedIcon));
    }

    private static boolean isPrivateIconFileName(String fileName) {
        return !TextUtils.isEmpty(fileName)
                && fileName.matches("[0-9a-fA-F-]{36}\\.img");
    }

    private static Bitmap decodePrivateIconFile(File file) {
        return decodePrivateIconFile(file, MAX_ICON_DIMENSION);
    }

    private static Bitmap decodePrivateIconFile(File file, int maxDimension) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getAbsolutePath(), bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = calculateSampleSize(
                bounds.outWidth, bounds.outHeight, maxDimension);
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        return BitmapFactory.decodeFile(file.getAbsolutePath(), options);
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
                Canvas canvas = new Canvas(bitmap);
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
        try (InputStream stream = openIconInputStream(context, uri)) {
            if (stream == null) return null;
            BitmapFactory.decodeStream(stream, null, bounds);
        } catch (Exception e) {
            Log.w(TAG, "Unable to read custom icon bounds: " + uri, e);
            return null;
        }

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight);

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sampleSize;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        try (InputStream stream = openIconInputStream(context, uri)) {
            return stream == null ? null : BitmapFactory.decodeStream(stream, null, options);
        } catch (Exception e) {
            Log.w(TAG, "Unable to decode custom icon: " + uri, e);
            return null;
        }
    }

    private static int calculateSampleSize(int width, int height) {
        return calculateSampleSize(width, height, MAX_ICON_DIMENSION);
    }

    private static int calculateSampleSize(int width, int height, int maxDimension) {
        int sampleSize = 1;
        while (Math.max(width / sampleSize, height / sampleSize) > maxDimension) {
            sampleSize *= 2;
        }
        return sampleSize;
    }

    private static InputStream openIconInputStream(Context context, Uri uri) throws IOException {
        if (LOCAL_ICON_SCHEME.equals(uri.getScheme())) {
            File file = getPrivateIconFile(context, uri);
            return file == null || !file.isFile() ? null : new FileInputStream(file);
        }
        return context.getContentResolver().openInputStream(uri);
    }

    private interface IconFileWriter {
        void write(File file) throws IOException;
    }

    private static String persistIconUri(Context context, Uri sourceUri) {
        return writePrivateIcon(context, file -> {
            try (InputStream input = context.getContentResolver().openInputStream(sourceUri);
                    FileOutputStream output = new FileOutputStream(file)) {
                if (input == null) throw new IOException("Selected icon provider returned no data");
                byte[] buffer = new byte[8192];
                long total = 0;
                int count;
                while ((count = input.read(buffer)) != -1) {
                    total += count;
                    if (total > MAX_ICON_FILE_BYTES) {
                        throw new IOException("Selected icon exceeds size limit");
                    }
                    output.write(buffer, 0, count);
                }
                output.getFD().sync();
            }
        });
    }

    private static String persistBitmap(Context context, Bitmap bitmap) {
        return writePrivateIcon(context, file -> {
            try (FileOutputStream output = new FileOutputStream(file)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw new IOException("Unable to encode custom icon");
                }
                output.getFD().sync();
            }
        });
    }

    private static String writePrivateIcon(Context context, IconFileWriter writer) {
        File directory = new File(context.getFilesDir(), "app_icon_overrides");
        if (!directory.isDirectory() && !directory.mkdirs()) {
            Log.e(TAG, "Unable to create private app icon directory: " + directory);
            return null;
        }

        File temporaryFile = null;
        File savedFile = null;
        try {
            temporaryFile = File.createTempFile("icon-", ".tmp", directory);
            writer.write(temporaryFile);
            if (temporaryFile.length() <= 0 || temporaryFile.length() > MAX_ICON_FILE_BYTES) {
                throw new IOException("Invalid custom icon file size: " + temporaryFile.length());
            }

            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(temporaryFile.getAbsolutePath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw new IOException("Selected file is not a supported image");
            }

            BitmapFactory.Options validation = new BitmapFactory.Options();
            validation.inSampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight);
            validation.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap testBitmap = BitmapFactory.decodeFile(
                    temporaryFile.getAbsolutePath(), validation);
            if (testBitmap == null) throw new IOException("Unable to decode selected image");
            testBitmap.recycle();

            String fileName = UUID.randomUUID().toString() + ".img";
            savedFile = new File(directory, fileName);
            if (!temporaryFile.renameTo(savedFile)) {
                throw new IOException("Unable to finalize private custom icon file");
            }
            return fileName;
        } catch (Exception e) {
            Log.w(TAG, "Unable to copy custom icon into private storage", e);
            if (savedFile != null) savedFile.delete();
            return null;
        } finally {
            if (temporaryFile != null) temporaryFile.delete();
        }
    }

    private static File getPrivateIconFile(Context context, Uri uri) {
        return getPrivateIconFile(context, uri.getLastPathSegment());
    }

    private static File getPrivateIconFile(Context context, String fileName) {
        if (!isPrivateIconFileName(fileName)) return null;
        File directory = new File(context.getFilesDir(), "app_icon_overrides");
        return new File(directory, fileName);
    }

    private static void deleteStoredIcon(Context context, String uriString) {
        try {
            if (isPrivateIconFileName(uriString)) {
                Set<String> library = context.getSharedPreferences(
                        PREFS_NAME, Context.MODE_PRIVATE)
                        .getStringSet(LIBRARY_ICONS_KEY, Collections.emptySet());
                if (library.contains(uriString)) return;
                File file = getPrivateIconFile(context, uriString);
                if (file != null) file.delete();
                return;
            }
            Uri uri = Uri.parse(uriString);
            if (LOCAL_ICON_SCHEME.equals(uri.getScheme())) {
                File file = getPrivateIconFile(context, uri);
                if (file != null) file.delete();
            } else if ("content".equals(uri.getScheme())) {
                context.getContentResolver().releasePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Unable to release old custom icon data: " + uriString, e);
        }
    }
}
