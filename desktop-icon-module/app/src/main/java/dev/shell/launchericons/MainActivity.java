package dev.shell.launchericons;

import android.app.Activity;

import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.util.Size;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.UserHandle;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.FileOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.github.libxposed.service.XposedService;

/** Single-app editor launched only from the target launcher's long-press menu. */
public final class MainActivity extends Activity {
    private static final String PREFS_GROUP = "trebuchet_icon_overrides";
    private static final int REQUEST_PICK_ICON = 7102;
    private static final String EXTRA_EDIT_COMPONENT =
            "dev.shell.launchericons.EDIT_COMPONENT";
    private static final String EXTRA_EDIT_USER_HASH =
            "dev.shell.launchericons.EDIT_USER_HASH";
    private static final String EXTRA_EDIT_LABEL =
            "dev.shell.launchericons.EDIT_LABEL";

    private final Handler mMainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mIoExecutor = Executors.newSingleThreadExecutor();
    private final LauncherIconApplication.ServiceReadyListener mServiceReadyListener =
            this::openPendingEditor;

    private String mPendingEditComponent;
    private String mPendingEditLabel;
    private int mPendingEditUserHash = Integer.MIN_VALUE;
    private int mServiceRetries;
    private boolean mEditorLoading;
    private boolean mEditorReady;
    private boolean mNameEdited;
    private boolean mApplyingLoadedName;
    private boolean mImportingIcon;
    private boolean mDestroyed;

    private AppEntry mEditingEntry;
    private EditText mNameInput;
    private ImageView mIconPreview;
    private Button mChooseButton;
    private Button mResetButton;
    private Button mConfirmButton;
    private Uri mPendingPickedUri;
    private Bitmap mPreviewBitmap;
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
        mPendingEditLabel = intent.getStringExtra(EXTRA_EDIT_LABEL);
        mPendingEditUserHash = intent.getIntExtra(
                EXTRA_EDIT_USER_HASH, Integer.MIN_VALUE);
        if (mPendingEditComponent == null || mPendingEditComponent.isEmpty()
                || mPendingEditUserHash == Integer.MIN_VALUE) {
            finish();
            return;
        }

        setTitle(R.string.app_name);
        buildEditorUi(mPendingEditLabel);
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
        mDestroyed = true;
        if (mPreviewBitmap != null && !mPreviewBitmap.isRecycled()) {
            mPreviewBitmap.recycle();
            mPreviewBitmap = null;
        }
        if (mNewIconFile != null && !mIconCommitted) {
            XposedService service = LauncherIconApplication.getService();
            String fileName = mNewIconFile;
            if (service != null) {
                mIoExecutor.execute(() -> service.deleteRemoteFile(fileName));
            }
        }
        mIoExecutor.shutdown();
        super.onDestroy();
    }

    private void openPendingEditor() {
        if (mEditorLoading || mEditorReady || isFinishing() || isDestroyed()) return;

        XposedService service = LauncherIconApplication.getService();
        if (service == null) {
            retryServiceConnection();
            return;
        }

        mEditorLoading = true;
        mIoExecutor.execute(() -> {
            try {
                if ((service.getFrameworkProperties() & XposedService.PROP_CAP_REMOTE) == 0) {
                    mMainHandler.post(() -> {
                        mEditorLoading = false;
                        retryServiceConnection();
                    });
                    return;
                }

                ComponentName target = ComponentName.unflattenFromString(mPendingEditComponent);
                if (target == null) throw new IllegalArgumentException("Invalid component");

                LauncherApps launcherApps = getSystemService(LauncherApps.class);
                if (launcherApps == null) {
                    throw new IllegalStateException("LauncherApps unavailable");
                }

                UserHandle selectedUser = null;
                for (UserHandle user : launcherApps.getProfiles()) {
                    if (user.hashCode() == mPendingEditUserHash) {
                        selectedUser = user;
                        break;
                    }
                }
                if (selectedUser == null) {
                    throw new IllegalStateException("Profile unavailable");
                }

                LauncherActivityInfo selectedActivity = null;
                for (LauncherActivityInfo activity :
                        launcherApps.getActivityList(target.getPackageName(), selectedUser)) {
                    if (target.equals(activity.getComponentName())) {
                        selectedActivity = activity;
                        break;
                    }
                }
                if (selectedActivity == null) {
                    throw new IllegalStateException("App unavailable");
                }

                AppEntry entry = new AppEntry(selectedActivity, selectedUser);
                SharedPreferences prefs = service.getRemotePreferences(PREFS_GROUP);
                String base = configBase(entry);
                String currentName = prefs.getString("label:" + base, entry.label);
                String iconFile = prefs.getString("icon:" + base, null);
                Drawable currentIcon = loadSavedIcon(service, iconFile);
                if (currentIcon == null) {
                    currentIcon = entry.activityInfo.getBadgedIcon(
                            getResources().getDisplayMetrics().densityDpi);
                }

                EditorData data = new EditorData(entry, currentName, currentIcon);
                mMainHandler.post(() -> applyEditorData(data));
            } catch (Throwable error) {
                mMainHandler.post(() -> {
                    mEditorLoading = false;
                    if (!mDestroyed && !isFinishing()) {
                        Toast.makeText(this, "无法打开所选应用的编辑界面",
                                Toast.LENGTH_LONG).show();
                        finish();
                    }
                });
            }
        });
    }

    private void retryServiceConnection() {
        if (mDestroyed || isFinishing()) return;
        if (mServiceRetries++ < 24) {
            mMainHandler.postDelayed(this::openPendingEditor, 250);
        } else {
            Toast.makeText(this, "无法连接 LSPosed 服务", Toast.LENGTH_LONG).show();
            finish();
        }
    }

    private void buildEditorUi(String initialLabel) {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(10), dp(14), dp(10));

        mNameInput = new EditText(this);
        mNameInput.setSingleLine(true);
        mNameInput.setTextSize(16);
        mNameInput.setHint(R.string.editor_name_hint);
        mNameInput.setText(initialLabel == null ? "" : initialLabel);
        mNameInput.addTextChangedListener(new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                if (!mApplyingLoadedName) mNameEdited = true;
            }

            @Override
            public void afterTextChanged(android.text.Editable s) {}
        });
        root.addView(mNameInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)));

        LinearLayout iconRow = new LinearLayout(this);
        iconRow.setOrientation(LinearLayout.HORIZONTAL);
        iconRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams iconRowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(42));
        iconRowParams.topMargin = dp(5);
        root.addView(iconRow, iconRowParams);

        mIconPreview = new ImageView(this);
        mIconPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        mIconPreview.setImageResource(android.R.drawable.sym_def_app_icon);
        iconRow.addView(mIconPreview, new LinearLayout.LayoutParams(dp(36), dp(36)));

        mChooseButton = new Button(this);
        mChooseButton.setText(R.string.choose_icon);
        mChooseButton.setTextSize(13);
        mChooseButton.setMinWidth(0);
        mChooseButton.setPadding(dp(6), 0, dp(6), 0);
        mChooseButton.setOnClickListener(view -> openIconPicker());
        LinearLayout.LayoutParams chooseParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        chooseParams.leftMargin = dp(8);
        iconRow.addView(mChooseButton, chooseParams);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actionsParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(44));
        actionsParams.topMargin = dp(6);
        root.addView(actions, actionsParams);

        mResetButton = new Button(this);
        mResetButton.setText(R.string.reset);
        mResetButton.setTextSize(12);
        mResetButton.setMinWidth(0);
        mResetButton.setPadding(dp(3), 0, dp(3), 0);
        mResetButton.setEnabled(false);
        mResetButton.setOnClickListener(view -> resetOverride());
        actions.addView(mResetButton, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        Button cancel = new Button(this);
        cancel.setText(R.string.cancel);
        cancel.setTextSize(12);
        cancel.setMinWidth(0);
        cancel.setPadding(dp(3), 0, dp(3), 0);
        cancel.setOnClickListener(view -> finish());
        LinearLayout.LayoutParams cancelParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        cancelParams.leftMargin = dp(4);
        actions.addView(cancel, cancelParams);

        mConfirmButton = new Button(this);
        mConfirmButton.setText(R.string.confirm);
        mConfirmButton.setTextSize(12);
        mConfirmButton.setMinWidth(0);
        mConfirmButton.setPadding(dp(3), 0, dp(3), 0);
        mConfirmButton.setEnabled(false);
        mConfirmButton.setOnClickListener(view -> saveOverride());
        LinearLayout.LayoutParams confirmParams = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        confirmParams.leftMargin = dp(4);
        actions.addView(mConfirmButton, confirmParams);

        setContentView(root);
        resizeEditorWindow();
    }

    private void applyEditorData(EditorData data) {
        mEditorLoading = false;
        if (mDestroyed || isFinishing()) return;

        mEditingEntry = data.entry;
        if (!mNameEdited) {
            mApplyingLoadedName = true;
            mNameInput.setText(data.name);
            mApplyingLoadedName = false;
        }
        mIconPreview.setImageDrawable(data.icon);
        mEditorReady = true;
        mResetButton.setEnabled(true);
        mConfirmButton.setEnabled(true);

        if (mPendingPickedUri != null) {
            Uri pending = mPendingPickedUri;
            mPendingPickedUri = null;
            importPickedIcon(pending);
        }
    }

    private void resizeEditorWindow() {
        if (getWindow() == null) return;

        int availableWidth = getResources().getDisplayMetrics().widthPixels - dp(48);
        int windowWidth = Math.min(dp(320), availableWidth);
        WindowManager.LayoutParams params = getWindow().getAttributes();
        params.width = Math.max(dp(280), windowWidth);
        params.height = WindowManager.LayoutParams.WRAP_CONTENT;
        params.gravity = Gravity.CENTER;
        params.alpha = 1f;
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
        if (mImportingIcon) return;

        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        // Open the device's internal shared-storage root directly, not the photo-picker home.
        Uri storageRoot = DocumentsContract.buildDocumentUri(
                "com.android.externalstorage.documents", "primary:");
        intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, storageRoot);
        startActivityForResult(intent, REQUEST_PICK_ICON);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_ICON || resultCode != RESULT_OK
                || data == null || data.getData() == null || mDestroyed) {
            return;
        }

        Uri uri = data.getData();
        if (!mEditorReady) {
            mPendingPickedUri = uri;
        } else {
            importPickedIcon(uri);
        }
    }

    private void importPickedIcon(Uri uri) {
        if (!mEditorReady || mImportingIcon || uri == null) return;
        XposedService service = LauncherIconApplication.getService();
        if (service == null) {
            Toast.makeText(this, "LSPosed 服务暂不可用", Toast.LENGTH_SHORT).show();
            return;
        }

        mImportingIcon = true;
        mChooseButton.setEnabled(false);
        String previousTempFile = mNewIconFile;

        mIoExecutor.execute(() -> {
            String fileName = null;
            Bitmap icon = null;
            try {
                icon = readSquareIcon(uri);
                if (icon == null) throw new IllegalArgumentException("Unsupported image");

                fileName = "icon_" + UUID.randomUUID().toString().replace("-", "") + ".png";
                try (ParcelFileDescriptor descriptor = service.openRemoteFile(fileName);
                     FileOutputStream output = new FileOutputStream(
                             descriptor.getFileDescriptor())) {
                    if (!icon.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                        throw new IOException("Unable to encode selected icon");
                    }
                    output.flush();
                }

                if (previousTempFile != null && !mIconCommitted) {
                    service.deleteRemoteFile(previousTempFile);
                }

                Bitmap imported = icon;
                String importedFile = fileName;
                mMainHandler.post(() -> {
                    if (mDestroyed || isFinishing()) {
                        service.deleteRemoteFile(importedFile);
                        if (!imported.isRecycled()) imported.recycle();
                        return;
                    }
                    Bitmap oldPreview = mPreviewBitmap;
                    mPreviewBitmap = imported;
                    mNewIconFile = importedFile;
                    mIconPreview.setImageDrawable(new BitmapDrawable(getResources(), imported));
                    mImportingIcon = false;
                    mChooseButton.setEnabled(true);
                    if (oldPreview != null && oldPreview != imported && !oldPreview.isRecycled()) {
                        oldPreview.recycle();
                    }
                });
            } catch (Throwable error) {
                if (fileName != null) {
                    try {
                        service.deleteRemoteFile(fileName);
                    } catch (Throwable ignored) {}
                }
                if (icon != null && !icon.isRecycled()) icon.recycle();
                mMainHandler.post(() -> {
                    if (!mDestroyed) {
                        mImportingIcon = false;
                        mChooseButton.setEnabled(true);
                        Toast.makeText(this, "导入图标失败", Toast.LENGTH_LONG).show();
                    }
                });
            }
        });
    }

    /**
     * Decode once at a bounded size, then center-crop and scale. The old path opened the
     * selected document twice (bounds pass + pixel pass) and later reopened the uploaded
     * remote file a third time just to refresh the preview.
     */
    private Bitmap readSquareIcon(Uri uri) throws IOException {
        ImageDecoder.Source source = ImageDecoder.createSource(getContentResolver(), uri);
        Bitmap decoded = ImageDecoder.decodeBitmap(source, (decoder, info, imageSource) -> {
            Size size = info.getSize();
            int width = size.getWidth();
            int height = size.getHeight();
            int largest = Math.max(width, height);
            float scale = Math.min(1f, 1024f / Math.max(1, largest));
            int targetWidth = Math.max(1, Math.round(width * scale));
            int targetHeight = Math.max(1, Math.round(height * scale));
            decoder.setTargetSize(targetWidth, targetHeight);
            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
        });

        int side = Math.min(decoded.getWidth(), decoded.getHeight());
        int left = (decoded.getWidth() - side) / 2;
        int top = (decoded.getHeight() - side) / 2;
        Bitmap cropped = Bitmap.createBitmap(decoded, left, top, side, side);
        Bitmap scaled = Bitmap.createScaledBitmap(cropped, 192, 192, true);

        if (cropped != decoded && !decoded.isRecycled()) decoded.recycle();
        if (scaled != cropped && !cropped.isRecycled()) cropped.recycle();
        return scaled;
    }

    private static final class EditorData {
        final AppEntry entry;
        final String name;
        final Drawable icon;

        EditorData(AppEntry entry, String name, Drawable icon) {
            this.entry = entry;
            this.name = name;
            this.icon = icon;
        }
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
