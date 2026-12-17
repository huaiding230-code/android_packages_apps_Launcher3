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
package com.android.launcher3.touch;

import static android.view.MotionEvent.ACTION_CANCEL;
import static android.view.MotionEvent.ACTION_DOWN;
import static android.view.MotionEvent.ACTION_MOVE;
import static android.view.MotionEvent.ACTION_UP;

import static com.android.launcher3.MotionEventsUtils.isTrackpadMultiFingerSwipe;

import android.graphics.PointF;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewConfiguration;

import com.android.launcher3.AbstractFloatingView;
import com.android.launcher3.DeviceProfile;
import com.android.launcher3.Launcher;
import com.android.launcher3.LauncherState;
import com.android.launcher3.util.TouchController;

import java.lang.reflect.Method;

/**
 * Expands the system notification shade when the user swipes down on the home screen.
 *
 * The standalone build excludes Quickstep's SystemUiProxy and StatusBarTouchController, so this
 * controller uses the platform status-bar manager directly.
 */
public final class NotificationShadeTouchController implements TouchController {

    private static final String TAG = "NotificationShadeTouch";
    private static final int TYPE_STATUS_BAR_SWIPE_DOWN_DISALLOW =
            AbstractFloatingView.TYPE_STATUS_BAR_SWIPE_DOWN_DISALLOW;

    private final Launcher mLauncher;
    private final float mTouchSlop;
    private final PointF mDownEvent = new PointF();

    private boolean mCanIntercept;
    private boolean mExpanded;

    public NotificationShadeTouchController(Launcher launcher) {
        mLauncher = launcher;
        mTouchSlop = ViewConfiguration.get(launcher).getScaledTouchSlop();
    }

    @Override
    public boolean onControllerInterceptTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == ACTION_DOWN) {
            mCanIntercept = canInterceptTouch(ev);
            mExpanded = false;
            if (!mCanIntercept) {
                return false;
            }
            mDownEvent.set(ev.getX(), ev.getY());
            return false;
        }

        if (!mCanIntercept) {
            if (action == ACTION_UP || action == ACTION_CANCEL) {
                clearGesture();
            }
            return false;
        }

        if (action == ACTION_MOVE) {
            float dy = ev.getY() - mDownEvent.y;
            float dx = ev.getX() - mDownEvent.x;
            if (dy > mTouchSlop && dy > Math.abs(dx)) {
                if (!mExpanded) {
                    mExpanded = true;
                    expandNotificationsPanel();
                }
                return true;
            }
            if (Math.abs(dx) > mTouchSlop) {
                mCanIntercept = false;
            }
        } else if (action == ACTION_UP || action == ACTION_CANCEL) {
            clearGesture();
        }
        return false;
    }

    @Override
    public boolean onControllerTouchEvent(MotionEvent ev) {
        int action = ev.getActionMasked();
        if (action == ACTION_UP || action == ACTION_CANCEL) {
            clearGesture();
        }
        return true;
    }

    private boolean canInterceptTouch(MotionEvent ev) {
        if (isTrackpadMultiFingerSwipe(ev)
                || mLauncher.getStateManager().getState() != LauncherState.NORMAL
                || AbstractFloatingView.getTopOpenViewWithType(
                        mLauncher, TYPE_STATUS_BAR_SWIPE_DOWN_DISALLOW) != null
                || ev.getSource() == InputDevice.SOURCE_MOUSE) {
            return false;
        }

        DeviceProfile dp = mLauncher.getDeviceProfile();
        return ev.getY() <= mLauncher.getDragLayer().getHeight() - dp.getInsets().bottom;
    }

    private void expandNotificationsPanel() {
        try {
            Object statusBar = mLauncher.getSystemService("statusbar");
            if (statusBar == null) {
                Log.w(TAG, "Status bar service is unavailable");
                return;
            }
            Method expand = statusBar.getClass().getMethod("expandNotificationsPanel");
            expand.invoke(statusBar);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.e(TAG, "Unable to expand notification panel", e);
        }
    }

    private void clearGesture() {
        mCanIntercept = false;
        mExpanded = false;
    }

    @Override
    public String dump() {
        return TAG + " mCanIntercept=" + mCanIntercept + " mExpanded=" + mExpanded;
    }
}
