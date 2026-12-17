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

package com.android.launcher3.popup;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.UserHandle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.GridLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;

import com.android.launcher3.Launcher;
import com.android.launcher3.R;
import com.android.launcher3.icons.AppIconOverrides;
import com.android.launcher3.model.data.ItemInfo;

import android.content.ComponentName;

/** Dialog and document-picker flow for editing one app's launcher label and icon. */
public final class AppIconEditor {

    private static final int REQUEST_IMPORT_LIBRARY_ICON = 0x4A72;

    private static ComponentName sComponent;
    private static UserHandle sUser;
    private static EditText sNameInput;
    private static AlertDialog sDialog;
    private static AlertDialog sIconPickerDialog;
    private static String sPendingLibraryIconFile;
    private static int sPendingBuiltInIconRes;
    private static final int[] BUILTIN_ICON_RES = {
            R.drawable.builtin_icon_camera,
            R.drawable.builtin_icon_phone,
            R.drawable.builtin_icon_messages,
            R.drawable.builtin_icon_browser,
            R.drawable.builtin_icon_mail,
            R.drawable.builtin_icon_calendar,
            R.drawable.builtin_icon_clock,
            R.drawable.builtin_icon_settings,
            R.drawable.builtin_icon_gallery,
            R.drawable.builtin_icon_music,
            R.drawable.builtin_icon_video,
            R.drawable.builtin_icon_files,
            R.drawable.builtin_icon_maps,
            R.drawable.builtin_icon_contacts,
            R.drawable.builtin_icon_calculator,
            R.drawable.builtin_icon_download,
            R.drawable.builtin_icon_security,
            R.drawable.builtin_icon_games,
            R.drawable.builtin_icon_shopping,
            R.drawable.builtin_icon_weather,
            R.drawable.builtin_icon_notes,
            R.drawable.builtin_icon_terminal
    };
    private static final int[] BUILTIN_ICON_LABELS = {
            R.string.builtin_icon_camera,
            R.string.builtin_icon_phone,
            R.string.builtin_icon_messages,
            R.string.builtin_icon_browser,
            R.string.builtin_icon_mail,
            R.string.builtin_icon_calendar,
            R.string.builtin_icon_clock,
            R.string.builtin_icon_settings,
            R.string.builtin_icon_gallery,
            R.string.builtin_icon_music,
            R.string.builtin_icon_video,
            R.string.builtin_icon_files,
            R.string.builtin_icon_maps,
            R.string.builtin_icon_contacts,
            R.string.builtin_icon_calculator,
            R.string.builtin_icon_download,
            R.string.builtin_icon_security,
            R.string.builtin_icon_games,
            R.string.builtin_icon_shopping,
            R.string.builtin_icon_weather,
            R.string.builtin_icon_notes,
            R.string.builtin_icon_terminal
    };

    private AppIconEditor() {}

    public static void show(Launcher launcher, ItemInfo item) {
        ComponentName component = item.getTargetComponent();
        if (component == null) return;

        dismissExistingDialog();
        sComponent = component;
        sUser = item.user;
        sPendingLibraryIconFile = null;
        sPendingBuiltInIconRes = 0;

        LinearLayout content = new LinearLayout(launcher);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = (int) (24 * launcher.getResources().getDisplayMetrics().density);
        content.setPadding(padding, padding / 2, padding, 0);

        sNameInput = new EditText(launcher);
        sNameInput.setSingleLine(true);
        sNameInput.setHint(R.string.edit_app_name_hint);
        sNameInput.setText(AppIconOverrides.getLabel(
                launcher, component, item.user, item.title == null ? "" : item.title.toString()));
        content.addView(sNameInput, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        Button builtInButton = new Button(launcher);
        builtInButton.setText(R.string.edit_app_icon_library);
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        buttonParams.topMargin = padding / 2;
        content.addView(builtInButton, buttonParams);
        builtInButton.setOnClickListener(v -> openIconLibrary(launcher));

        AlertDialog dialog = new AlertDialog.Builder(launcher)
                .setTitle(R.string.edit_app)
                .setView(content)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(android.R.string.cancel, null)
                .setNeutralButton(R.string.edit_app_reset, null)
                .create();
        sDialog = dialog;
        dialog.setOnShowListener(ignored -> {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                if (!applyPendingIcon(launcher)) {
                    Toast.makeText(launcher, R.string.edit_app_library_import_failed,
                            Toast.LENGTH_LONG).show();
                    return;
                }
                AppIconOverrides.setLabel(launcher, sComponent, sUser,
                        sNameInput.getText().toString());
                launcher.refreshAppIconOverrides(sComponent.getPackageName(), sUser);
                dialog.dismiss();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                sPendingLibraryIconFile = null;
                sPendingBuiltInIconRes = 0;
                AppIconOverrides.reset(launcher, sComponent, sUser);
                launcher.refreshAppIconOverrides(sComponent.getPackageName(), sUser);
                dialog.dismiss();
            });
        });
        dialog.setOnDismissListener(ignored -> clearState(dialog));
        dialog.show();
    }

    private static boolean applyPendingIcon(Launcher launcher) {
        if (sComponent == null || sUser == null) return false;
        if (sPendingBuiltInIconRes != 0) {
            return AppIconOverrides.setBuiltInIcon(
                    launcher, sComponent, sUser, sPendingBuiltInIconRes);
        }
        if (sPendingLibraryIconFile != null) {
            return AppIconOverrides.setIconFromLibrary(
                    launcher, sComponent, sUser, sPendingLibraryIconFile);
        }
        return true;
    }

    private static void openIconLibrary(Launcher launcher) {
        int spacing = dp(8, launcher);
        LinearLayout content = new LinearLayout(launcher);
        content.setOrientation(LinearLayout.VERTICAL);

        Button importButton = new Button(launcher);
        importButton.setText(R.string.edit_app_library_import);
        importButton.setOnClickListener(v -> openLibraryImportPicker(launcher));
        content.addView(importButton, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        GridLayout grid = new GridLayout(launcher);
        grid.setColumnCount(5);
        grid.setPadding(spacing, spacing, spacing, spacing);

        // Show the newest imported images first, before the built-in icon set.
        int customIndex = 1;
        for (String fileName : AppIconOverrides.getLibraryIconFiles(launcher)) {
            Bitmap bitmap = AppIconOverrides.getLibraryIconBitmap(launcher, fileName);
            if (bitmap == null) continue;
            final String selectedFile = fileName;
            LinearLayout tile = new LinearLayout(launcher);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setPadding(spacing / 3, spacing, spacing / 3, spacing);
            ImageView image = new ImageView(launcher);
            image.setImageBitmap(bitmap);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            tile.addView(image, new LinearLayout.LayoutParams(dp(56, launcher), dp(56, launcher)));
            TextView label = new TextView(launcher);
            label.setText(launcher.getString(R.string.edit_app_library_custom_item, customIndex++));
            label.setTextSize(10);
            label.setGravity(Gravity.CENTER);
            label.setMaxLines(1);
            tile.addView(label, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            int position = grid.getChildCount();
            GridLayout.LayoutParams params = new GridLayout.LayoutParams(
                    GridLayout.spec(position / 5), GridLayout.spec(position % 5, 1f));
            params.width = 0;
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            params.setMargins(spacing / 4, spacing / 4, spacing / 4, spacing / 4);
            grid.addView(tile, params);
            tile.setOnClickListener(v -> {
                if (sComponent == null || sUser == null) return;
                sPendingLibraryIconFile = selectedFile;
                sPendingBuiltInIconRes = 0;
                if (sIconPickerDialog != null) sIconPickerDialog.dismiss();
            });
        }

        for (int i = 0; i < BUILTIN_ICON_RES.length; i++) {
            final int iconRes = BUILTIN_ICON_RES[i];
            LinearLayout tile = new LinearLayout(launcher);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setPadding(spacing / 3, spacing, spacing / 3, spacing);
            ImageView image = new ImageView(launcher);
            image.setImageResource(iconRes);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            tile.addView(image, new LinearLayout.LayoutParams(dp(56, launcher), dp(56, launcher)));
            TextView label = new TextView(launcher);
            label.setText(BUILTIN_ICON_LABELS[i]);
            label.setTextSize(10);
            label.setGravity(Gravity.CENTER);
            label.setMaxLines(1);
            tile.addView(label, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            int position = grid.getChildCount();
            GridLayout.LayoutParams params = new GridLayout.LayoutParams(
                    GridLayout.spec(position / 5), GridLayout.spec(position % 5, 1f));
            params.width = 0;
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            params.setMargins(spacing / 4, spacing / 4, spacing / 4, spacing / 4);
            grid.addView(tile, params);
            tile.setOnClickListener(v -> {
                if (sComponent == null || sUser == null) return;
                sPendingBuiltInIconRes = iconRes;
                sPendingLibraryIconFile = null;
                if (sIconPickerDialog != null) sIconPickerDialog.dismiss();
            });
        }

        ScrollView scroll = new ScrollView(launcher);
        scroll.addView(grid, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        android.util.DisplayMetrics metrics = launcher.getResources().getDisplayMetrics();
        int dialogWidth = Math.min(metrics.widthPixels - dp(24, launcher), dp(560, launcher));
        int dialogHeight = Math.min(dp(600, launcher), metrics.heightPixels - dp(64, launcher));
        dialogHeight = Math.max(dp(260, launcher), dialogHeight);
        int scrollHeight = Math.max(dp(148, launcher), dialogHeight - dp(112, launcher));
        content.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, scrollHeight));

        sIconPickerDialog = new AlertDialog.Builder(launcher)
                .setTitle(R.string.edit_app_icon_library)
                .setView(content)
                .setNegativeButton(android.R.string.cancel, null).create();
        sIconPickerDialog.setOnDismissListener(ignored -> sIconPickerDialog = null);
        sIconPickerDialog.show();
        if (sIconPickerDialog.getWindow() != null) {
            sIconPickerDialog.getWindow().setLayout(dialogWidth, dialogHeight);
        }
    }

    private static void openLibraryImportPicker(Launcher launcher) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            launcher.startActivityForResult(intent, REQUEST_IMPORT_LIBRARY_ICON);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(launcher, R.string.edit_app_library_import_failed,
                    Toast.LENGTH_LONG).show();
        }
    }

    private static int dp(int value, Launcher launcher) {
        return (int) (value * launcher.getResources().getDisplayMetrics().density + 0.5f);
    }


    public static boolean onActivityResult(Launcher launcher, int requestCode, int resultCode,
            @Nullable Intent data) {
        if (requestCode != REQUEST_IMPORT_LIBRARY_ICON) return false;
        if (resultCode == Launcher.RESULT_OK && data != null && data.getData() != null) {
            if (AppIconOverrides.addIconToLibrary(launcher, data.getData())) {
                if (sIconPickerDialog != null) sIconPickerDialog.dismiss();
                Toast.makeText(launcher, R.string.edit_app_library_imported,
                        Toast.LENGTH_SHORT).show();
                openIconLibrary(launcher);
            } else {
                Toast.makeText(launcher, R.string.edit_app_library_import_failed,
                        Toast.LENGTH_LONG).show();
            }
        }
        return true;
    }

    private static void dismissExistingDialog() {
        if (sDialog != null && sDialog.isShowing()) {
            sDialog.dismiss();
        }
        clearState(sDialog);
    }

    private static void clearState(AlertDialog dialog) {
        if (sDialog != dialog) return;
        sDialog = null;
        sNameInput = null;
        sComponent = null;
        sUser = null;
        sPendingLibraryIconFile = null;
        sPendingBuiltInIconRes = 0;
    }
}
