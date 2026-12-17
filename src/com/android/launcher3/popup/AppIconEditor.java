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

    private static final int REQUEST_PICK_ICON = 0x4A71;

    private static Launcher sLauncher;
    private static ComponentName sComponent;
    private static UserHandle sUser;
    private static EditText sNameInput;
    private static Button sChooseIconButton;
    private static AlertDialog sDialog;
    private static AlertDialog sIconPickerDialog;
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
        sLauncher = launcher;
        sComponent = component;
        sUser = item.user;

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
        builtInButton.setText(R.string.edit_app_builtin_icons);
        LinearLayout.LayoutParams buttonParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        buttonParams.topMargin = padding / 2;
        content.addView(builtInButton, buttonParams);
        builtInButton.setOnClickListener(v -> openBuiltInIconPicker(launcher));

        sChooseIconButton = new Button(launcher);
        sChooseIconButton.setText(R.string.edit_app_choose_icon);
        LinearLayout.LayoutParams fileParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        fileParams.topMargin = padding / 4;
        content.addView(sChooseIconButton, fileParams);
        sChooseIconButton.setOnClickListener(v -> openIconPicker(launcher));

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
                AppIconOverrides.setLabel(launcher, sComponent, sUser,
                        sNameInput.getText().toString());
                launcher.refreshAppIconOverrides(sComponent.getPackageName(), sUser);
                Toast.makeText(launcher, R.string.edit_app_updated, Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                AppIconOverrides.reset(launcher, sComponent, sUser);
                launcher.refreshAppIconOverrides(sComponent.getPackageName(), sUser);
                Toast.makeText(launcher, R.string.edit_app_updated, Toast.LENGTH_SHORT).show();
                dialog.dismiss();
            });
        });
        dialog.setOnDismissListener(ignored -> clearState(dialog));
        dialog.show();
    }

    private static void openBuiltInIconPicker(Launcher launcher) {
        int spacing = dp(8, launcher);
        GridLayout grid = new GridLayout(launcher);
        grid.setColumnCount(4);
        grid.setPadding(spacing, spacing, spacing, spacing);
        for (int i = 0; i < BUILTIN_ICON_RES.length; i++) {
            final int iconRes = BUILTIN_ICON_RES[i];
            LinearLayout tile = new LinearLayout(launcher);
            tile.setOrientation(LinearLayout.VERTICAL);
            tile.setGravity(Gravity.CENTER);
            tile.setPadding(spacing / 2, spacing, spacing / 2, spacing);
            ImageView image = new ImageView(launcher);
            image.setImageResource(iconRes);
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            tile.addView(image, new LinearLayout.LayoutParams(dp(52, launcher), dp(52, launcher)));
            TextView label = new TextView(launcher);
            label.setText(BUILTIN_ICON_LABELS[i]);
            label.setTextSize(11);
            label.setGravity(Gravity.CENTER);
            label.setMaxLines(1);
            tile.addView(label, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            GridLayout.LayoutParams params = new GridLayout.LayoutParams(
                    GridLayout.spec(i / 4), GridLayout.spec(i % 4, 1f));
            params.width = 0;
            params.height = ViewGroup.LayoutParams.WRAP_CONTENT;
            params.setMargins(spacing / 3, spacing / 3, spacing / 3, spacing / 3);
            grid.addView(tile, params);
            tile.setOnClickListener(v -> {
                if (sComponent == null || sUser == null) return;
                if (AppIconOverrides.setBuiltInIcon(launcher, sComponent, sUser, iconRes)) {
                    launcher.refreshAppIconOverrides(sComponent.getPackageName(), sUser);
                    Toast.makeText(launcher, R.string.edit_app_updated, Toast.LENGTH_SHORT).show();
                    if (sIconPickerDialog != null) sIconPickerDialog.dismiss();
                    if (sDialog != null) sDialog.dismiss();
                }
            });
        }
        ScrollView scroll = new ScrollView(launcher);
        scroll.addView(grid, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sIconPickerDialog = new AlertDialog.Builder(launcher)
                .setTitle(R.string.edit_app_builtin_icons).setView(scroll)
                .setNegativeButton(android.R.string.cancel, null).create();
        sIconPickerDialog.setOnDismissListener(ignored -> sIconPickerDialog = null);
        sIconPickerDialog.show();
    }

    private static int dp(int value, Launcher launcher) {
        return (int) (value * launcher.getResources().getDisplayMetrics().density + 0.5f);
    }

    private static void openIconPicker(Launcher launcher) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            launcher.startActivityForResult(intent, REQUEST_PICK_ICON);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(launcher, R.string.edit_app_icon_permission_error,
                    Toast.LENGTH_LONG).show();
        }
    }

    public static boolean onActivityResult(Launcher launcher, int requestCode, int resultCode,
            @Nullable Intent data) {
        if (requestCode != REQUEST_PICK_ICON) return false;
        if (resultCode == Launcher.RESULT_OK && data != null && data.getData() != null
                && sComponent != null && sUser != null) {
            Uri uri = data.getData();
            if (AppIconOverrides.setIconUri(
                    launcher, sComponent, sUser, uri, data.getFlags())) {
                if (sChooseIconButton != null) {
                    sChooseIconButton.setText(R.string.edit_app_choose_icon);
                }
                launcher.refreshAppIconOverrides(sComponent.getPackageName(), sUser);
                Toast.makeText(launcher, R.string.edit_app_updated, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(launcher, R.string.edit_app_icon_permission_error,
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
        sChooseIconButton = null;
        sLauncher = null;
        sComponent = null;
        sUser = null;
    }
}
