package dev.shell.launchericons;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.UserHandle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.List;
import java.util.UUID;

import io.github.libxposed.service.XposedService;

/** Single-app editor launched only from the target launcher's long-press menu. */
public final class MainActivity extends Activity {
    private static final String PREFS_GROUP = "trebuchet_icon_overrides";
    private static final int REQUEST_PICK_ICON = 7102;
    private static final String EXTRA_EDIT_COMPONENT =
            "dev.shell.launchericons.EDIT_COMPONENT";
    private static final String EXTRA_EDIT_USER_HASH =
            "dev.shell.launchericons.EDIT_USER_HASH";

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final LauncherIconApplication.ServiceReadyListener mServiceReadyListener =
            this::openPendingEditor;

    private String mPendingEditComponent;
    private int mPendingEditUserHash = Integer.MIN_VALUE;
    private int mServiceRetries;
    private boolean mEditorOpened;

    private AppEntry mEditingEntry;
    private EditText mNameInput;
    private ImageView mIconPreview;
    private String mNewIconFile;
    private boolean mIconCommitted;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = getIntent();
        if (intent == null) {
            finish();
            return;
        }

        mPendingEditComponent = intent.getStringExtra(EXTRA_EDIT_COMPONENT);
        mPendingEditUserHash = intent.getIntExtra(
                EXTRA_EDIT_USER_HASH, Integer.MIN_VALUE);
        if (mPendingEditComponent == null || mPendingEditComponent.isEmpty()
                || mPendingEditUserHash == Integer.MIN_VALUE) {
            finish();
            return;
        }

        setTitle(R.string.app_name);
        TextView loading = new TextView(this);
        loading.setText(R.string.loading_editor);
        loading.setGravity(Gravity.CENTER);
        setContentView(loading);
        resizeEditorWindow();
    }

    @Override
    protected void onStart() {
        super.onStart();
        LauncherIconApplication.setServiceReadyListener(mServiceReadyListener);
    }

    @Override
    protected void onStop() {
        LauncherIconApplication.clearServiceReadyListener(mServiceReadyListener);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (mNewIconFile != null && !mIconCommitted) {
            XposedService service = LauncherIconApplication.getService();
            if (service != null) {
                service.deleteRemoteFile(mNewIconFile);
            }
        }
        super.onDestroy();
    }

    private void openPendingEditor() {
        if (mEditorOpened || isFinishing() || isDestroyed()) return;

        XposedService service = LauncherIconApplication.getService();
        if (service == null
                || (service.getFrameworkProperties() & XposedService.PROP_CAP_REMOTE) == 0) {
            if (mServiceRetries++ < 24) {
                mMainHandler.postDelayed(this::openPendingEditor, 250);
            } else {
                Toast.makeText(this, "无法连接 LSPosed 服务", Toast.LENGTH_LONG).show();
                finish();
            }
            return;
        }

        try {
            ComponentName target = ComponentName.unflattenFromString(mPendingEditComponent);
            if (target == null) throw new IllegalArgumentException("Invalid component");

            LauncherApps launcherApps = getSystemService(LauncherApps.class);
            if (launcherApps == null) throw new IllegalStateException("LauncherApps unavailable");

            UserHandle selectedUser = null;
            for (UserHandle user : launcherApps.getProfiles()) {
                // Match the same stable per-profile key used by the stored override entries.
                if (user.hashCode() == mPendingEditUserHash) {
                    selectedUser = user;
                    break;
                }
            }
            if (selectedUser == null) throw new IllegalStateException("Profile unavailable");

            LauncherActivityInfo selectedActivity = null;
            List<LauncherActivityInfo> activities =
                    launcherApps.getActivityList(target.getPackageName(), selectedUser);
            for (LauncherActivityInfo activity : activities) {
                if (target.equals(activity.getComponentName())) {
                    selectedActivity = activity;
                    break;
                }
            }
            if (selectedActivity == null) throw new IllegalStateException("App unavailable");

            mEditingEntry = new AppEntry(selectedActivity, selectedUser);
            mEditorOpened = true;
            showEditor(service);
        } catch (Throwable error) {
            Toast.makeText(this, "无法打开所选应用的编辑界面", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void showEditor(XposedService service) {
        AppEntry entry = mEditingEntry;
        if (entry == null) {
            finish();
            return;
        }

        SharedPreferences prefs = service.getRemotePreferences(PREFS_GROUP);
        String base = configBase(entry);
        String currentName = prefs.getString("label:" + base, entry.label);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(16));
        root.setMinimumWidth(dp(280));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        mIconPreview = new ImageView(this);
        mIconPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        header.addView(mIconPreview, new LinearLayout.LayoutParams(dp(52), dp(52)));

        TextView heading = new TextView(this);
        heading.setText(entry.label);
        heading.setTextSize(17);
        heading.setMaxLines(1);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams headingParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        headingParams.leftMargin = dp(14);
        header.addView(heading, headingParams);

        Drawable currentIcon = loadSavedIcon(service, prefs.getString("icon:" + base, null));
        if (currentIcon == null) {
            currentIcon = entry.activityInfo.getBadgedIcon(
                    getResources().getDisplayMetrics().densityDpi);
        }
        mIconPreview.setImageDrawable(currentIcon);

        mNameInput = new EditText(this);
        mNameInput.setSingleLine(true);
        mNameInput.setTextSize(16);
        mNameInput.setHint(R.string.editor_name_hint);
        mNameInput.setText(currentName);
        LinearLayout.LayoutParams nameParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54));
        nameParams.topMargin = dp(12);
        root.addView(mNameInput, nameParams);

        Button choose = new Button(this);
        choose.setText(R.string.choose_icon);
        choose.setOnClickListener(view -> openIconPicker());
        LinearLayout.LayoutParams chooseParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        chooseParams.topMargin = dp(8);
        root.addView(choose, chooseParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        actionsParams.topMargin = dp(10);
        root.addView(actions, actionsParams);

        Button reset = new Button(this);
        reset.setText(R.string.reset);
        reset.setTextSize(13);
        reset.setOnClickListener(view -> resetOverride());
        actions.addView(reset, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        Button cancel = new Button(this);
        cancel.setText(R.string.cancel);
        cancel.setTextSize(13);
        cancel.setOnClickListener(view -> finish());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        cancelParams.leftMargin = dp(4);
        actions.addView(cancel, cancelParams);

        Button confirm = new Button(this);
        confirm.setText(R.string.confirm);
        confirm.setTextSize(13);
        confirm.setOnClickListener(view -> saveOverride());
        LinearLayout.LayoutParams confirmParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        confirmParams.leftMargin = dp(4);
        actions.addView(confirm, confirmParams);

        setContentView(root);
        resizeEditorWindow();
    }

    private void resizeEditorWindow() {
        if (getWindow() == null) return;

        int availableWidth = getResources().getDisplayMetrics().widthPixels - dp(40);
        int windowWidth = Math.min(dp(360), availableWidth);
        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.width = Math.max(dp(280), windowWidth);
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        params.gravity = Gravity.CENTER;
        params.dimAmount = 0.32f;
        params.flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND;
        getWindow().setAttributes(params);
        getWindow().setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                        | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
    }

    private Drawable loadSavedIcon(XposedService service, String fileName) {
        if (fileName == null || fileName.isEmpty()) return null;
        try (ParcelFileDescriptor descriptor = service.openRemoteFile(fileName)) {
            Bitmap bitmap = BitmapFactory.decodeFileDescriptor(descriptor.getFileDescriptor());
            return bitmap == null ? null : new BitmapDrawable(getResources(), bitmap);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void openIconPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_PICK_ICON);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_ICON || resultCode != RESULT_OK
                || data == null || data.getData() == null || mEditingEntry == null) {
            return;
        }

        try {
            XposedService service = LauncherIconApplication.getService();
            if (service == null) throw new IllegalStateException();

            Bitmap icon = readSquareIcon(data.getData());
            if (icon == null) throw new IllegalArgumentException();

            String fileName = "icon_" + UUID.randomUUID().toString().replace("-", "") + ".png";
            try (ParcelFileDescriptor descriptor = service.openRemoteFile(fileName);
                 FileOutputStream output = new FileOutputStream(descriptor.getFileDescriptor())) {
                if (!icon.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw new IllegalStateException();
                }
                output.flush();
            } finally {
                if (!icon.isRecycled()) icon.recycle();
            }

            if (mNewIconFile != null && !mIconCommitted) {
                service.deleteRemoteFile(mNewIconFile);
            }
            mNewIconFile = fileName;
            mIconPreview.setImageDrawable(loadSavedIcon(service, fileName));
        } catch (Throwable error) {
            Toast.makeText(this, "导入图标失败", Toast.LENGTH_LONG).show();
        }
    }

    private Bitmap readSquareIcon(Uri uri) throws Exception {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            BitmapFactory.decodeStream(input, null, bounds);
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

        int sample = 1;
        int max = Math.max(bounds.outWidth, bounds.outHeight);
        while (max / sample > 1024) sample *= 2;

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        Bitmap source;
        try (InputStream input = getContentResolver().openInputStream(uri)) {
            if (input == null) return null;
            source = BitmapFactory.decodeStream(input, null, options);
        }
        if (source == null) return null;

        int side = Math.min(source.getWidth(), source.getHeight());
        int left = (source.getWidth() - side) / 2;
        int top = (source.getHeight() - side) / 2;
        Bitmap crop = Bitmap.createBitmap(source, left, top, side, side);
        Bitmap scaled = Bitmap.createScaledBitmap(crop, 192, 192, true);
        if (source != crop && !source.isRecycled()) source.recycle();
        if (scaled != crop && !crop.isRecycled()) crop.recycle();
        return scaled;
    }

    private void saveOverride() {
        try {
            XposedService service = LauncherIconApplication.getService();
            if (service == null) throw new IllegalStateException();
            AppEntry entry = mEditingEntry;
            if (entry == null) return;

            String base = configBase(entry);
            SharedPreferences prefs = service.getRemotePreferences(PREFS_GROUP);
            String oldIcon = prefs.getString("icon:" + base, null);
            String name = mNameInput.getText().toString().trim();

            SharedPreferences.Editor editor = prefs.edit();
            if (name.isEmpty() || name.equals(entry.label)) {
                editor.remove("label:" + base);
            } else {
                editor.putString("label:" + base, name);
            }
            if (mNewIconFile != null) {
                editor.putString("icon:" + base, mNewIconFile);
            }
            if (!editor.commit()) throw new IllegalStateException();

            mIconCommitted = true;
            if (oldIcon != null && mNewIconFile != null && !oldIcon.equals(mNewIconFile)) {
                service.deleteRemoteFile(oldIcon);
            }
            finish();
        } catch (Throwable error) {
            Toast.makeText(this, "保存失败", Toast.LENGTH_LONG).show();
        }
    }

    private void resetOverride() {
        try {
            XposedService service = LauncherIconApplication.getService();
            if (service == null) throw new IllegalStateException();
            AppEntry entry = mEditingEntry;
            if (entry == null) return;

            String base = configBase(entry);
            SharedPreferences prefs = service.getRemotePreferences(PREFS_GROUP);
            String oldIcon = prefs.getString("icon:" + base, null);
            boolean saved = prefs.edit()
                    .remove("label:" + base)
                    .remove("icon:" + base)
                    .commit();
            if (!saved) throw new IllegalStateException();

            if (oldIcon != null) service.deleteRemoteFile(oldIcon);
            if (mNewIconFile != null && !mIconCommitted) {
                service.deleteRemoteFile(mNewIconFile);
                mNewIconFile = null;
            }
            mIconCommitted = true;
            finish();
        } catch (Throwable error) {
            Toast.makeText(this, "恢复失败", Toast.LENGTH_LONG).show();
        }
    }

    private static String configBase(AppEntry entry) {
        return entry.user.hashCode() + ":" + entry.component.flattenToString();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private static final class AppEntry {
        final LauncherActivityInfo activityInfo;
        final UserHandle user;
        final ComponentName component;
        final String label;

        AppEntry(LauncherActivityInfo info, UserHandle user) {
            this.activityInfo = info;
            this.user = user;
            this.component = info.getComponentName();
            this.label = info.getLabel().toString();
        }
    }
}
