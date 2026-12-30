/*
 * Copyright (C) 2026 Lunaris CLO
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.launcher3.touch;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import com.android.launcher3.AbstractFloatingView;
import com.android.launcher3.Launcher;
import com.android.launcher3.LauncherPrefChangeListener;
import com.android.launcher3.LauncherPrefs;
import com.android.launcher3.LauncherState;
import com.android.launcher3.util.TouchController;

/**
 * Detects a two-finger pinch-in gesture on the home screen to enter Home screen
 * editing mode ({@link LauncherState#EDIT_MODE}), pinch-out while in edit mode
 * to return to {@link LauncherState#NORMAL} and pinch-out on the home screen to
 * open Parallel Space when enabled.
 */
public class PinchToEditModeTouchController implements TouchController {

    private static final float PINCH_IN_RATIO = 0.88f;
    private static final float PINCH_OUT_RATIO = 1.15f;
    private static final float MIN_SPAN_DELTA_DP = 32f;
    private static final String PARALLEL_SPACE_SETTING_ENABLED = "parallel_space_enabled";
    private static final String PARALLEL_SPACE_PACKAGE = "com.alai.parallelspace";
    private static final String ACTION_PARALLEL_SPACE_OPEN =
            "com.alai.action.PARALLEL_SPACE_OPEN";

    private final Launcher mLauncher;
    private final Context mAppContext;
    private final float mMinSpanDeltaPx;
    private final String mPrefKey;
    private volatile boolean mPinchEnabled;
    private volatile boolean mParallelSpaceEnabled;
    private boolean mPrefListenerRegistered;

    private final LauncherPrefChangeListener mPrefListener;
    private final ContentObserver mParallelSpaceObserver;

    private boolean mTracking;
    private boolean mTriggered;
    private float mStartSpan;

    public PinchToEditModeTouchController(Launcher launcher) {
        mLauncher = launcher;
        mAppContext = launcher.getApplicationContext();
        mMinSpanDeltaPx = MIN_SPAN_DELTA_DP * launcher.getResources().getDisplayMetrics().density;
        mPrefKey = LauncherPrefs.PINCH_TO_EDIT_HOME.getSharedPrefKey();
        mPinchEnabled = LauncherPrefs.PINCH_TO_EDIT_HOME.get(mAppContext);
        mParallelSpaceEnabled = isParallelSpaceEnabled(mAppContext);
        mPrefListener = key -> {
            if (mPrefKey.equals(key)) {
                mPinchEnabled = LauncherPrefs.PINCH_TO_EDIT_HOME.get(mAppContext);
            }
        };
        mParallelSpaceObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                mParallelSpaceEnabled = isParallelSpaceEnabled(mAppContext);
            }
        };

        final View dragLayer = launcher.getDragLayer();
        if (dragLayer != null) {
            dragLayer.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(View v) {
                    registerPrefListener();
                }

                @Override
                public void onViewDetachedFromWindow(View v) {
                    unregisterPrefListener();
                }
            });
            if (dragLayer.isAttachedToWindow()) {
                registerPrefListener();
            }
        }
    }

    private void registerPrefListener() {
        if (!mPrefListenerRegistered) {
            LauncherPrefs.get(mAppContext).addListener(
                    mPrefListener, LauncherPrefs.PINCH_TO_EDIT_HOME);
            mPinchEnabled = LauncherPrefs.PINCH_TO_EDIT_HOME.get(mAppContext);
            try {
                mAppContext.getContentResolver().registerContentObserver(
                        Settings.Secure.getUriFor(PARALLEL_SPACE_SETTING_ENABLED),
                        false,
                        mParallelSpaceObserver);
            } catch (Exception ignored) {
            }
            mParallelSpaceEnabled = isParallelSpaceEnabled(mAppContext);
            mPrefListenerRegistered = true;
        }
    }

    private void unregisterPrefListener() {
        if (mPrefListenerRegistered) {
            LauncherPrefs.get(mAppContext).removeListener(
                    mPrefListener, LauncherPrefs.PINCH_TO_EDIT_HOME);
            try {
                mAppContext.getContentResolver().unregisterContentObserver(mParallelSpaceObserver);
            } catch (Exception ignored) {
            }
            mPrefListenerRegistered = false;
        }
    }

    @Override
    public boolean onControllerInterceptTouchEvent(MotionEvent ev) {
        final int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_CANCEL
                || action == MotionEvent.ACTION_UP) {
            reset();
            return false;
        }

        if (ev.getPointerCount() != 2) {
            if (ev.getPointerCount() < 2) {
                reset();
            }
            return mTriggered;
        }

        if (!canHandlePinch()) {
            reset();
            return false;
        }

        final float span = computeSpan(ev);
        if (!mTracking) {
            mTracking = true;
            mStartSpan = span;
            // Wait until the pinch actually moves in an enabled direction before stealing touch.
            return false;
        }

        if (mTriggered || mStartSpan <= 0f) {
            return mTriggered;
        }

        if (mLauncher.isInState(LauncherState.NORMAL)) {
            if (handleNormalPinch(span)) {
                return true;
            }
        } else if (mLauncher.isInState(LauncherState.EDIT_MODE) && mPinchEnabled) {
            if (span > mStartSpan * PINCH_OUT_RATIO && (span - mStartSpan) >= mMinSpanDeltaPx) {
                mTriggered = true;
                mLauncher.getWorkspace().performHapticFeedback(
                        HapticFeedbackConstants.LONG_PRESS,
                        HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                mLauncher.getStateManager().goToState(LauncherState.NORMAL);
                return true;
            }
        }

        return false;
    }

    @Override
    public boolean onControllerTouchEvent(MotionEvent ev) {
        final int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            final boolean wasTracking = mTracking;
            reset();
            return wasTracking;
        }
        if (ev.getPointerCount() == 2 && canHandlePinch() && mTracking && !mTriggered) {
            final float span = computeSpan(ev);
            if (mStartSpan > 0f) {
                if (mLauncher.isInState(LauncherState.NORMAL)) {
                    handleNormalPinch(span);
                } else if (mLauncher.isInState(LauncherState.EDIT_MODE) && mPinchEnabled
                        && span > mStartSpan * PINCH_OUT_RATIO
                        && (span - mStartSpan) >= mMinSpanDeltaPx) {
                    mTriggered = true;
                    mLauncher.getWorkspace().performHapticFeedback(
                            HapticFeedbackConstants.LONG_PRESS,
                            HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
                    mLauncher.getStateManager().goToState(LauncherState.NORMAL);
                }
            }
        }
        return mTracking || mTriggered;
    }

    private boolean handleNormalPinch(float span) {
        if (mPinchEnabled
                && span < mStartSpan * PINCH_IN_RATIO
                && (mStartSpan - span) >= mMinSpanDeltaPx) {
            mTriggered = true;
            mLauncher.getWorkspace().performHapticFeedback(
                    HapticFeedbackConstants.LONG_PRESS,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            mLauncher.getStateManager().goToState(LauncherState.EDIT_MODE);
            return true;
        }
        if (mParallelSpaceEnabled
                && span > mStartSpan * PINCH_OUT_RATIO
                && (span - mStartSpan) >= mMinSpanDeltaPx) {
            mTriggered = true;
            mLauncher.getWorkspace().performHapticFeedback(
                    HapticFeedbackConstants.LONG_PRESS,
                    HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING);
            launchParallelSpace();
            return true;
        }
        return false;
    }

    private boolean canHandlePinch() {
        if (!mPinchEnabled && !mParallelSpaceEnabled) {
            return false;
        }
        if (AbstractFloatingView.getTopOpenView(mLauncher) != null) {
            return false;
        }
        if (mLauncher.getDragController().isDragging()) {
            return false;
        }
        if (mLauncher.getWorkspace() != null && mLauncher.getWorkspace().isPageInTransition()) {
            return false;
        }
        return mLauncher.isInState(LauncherState.NORMAL)
                || mLauncher.isInState(LauncherState.EDIT_MODE);
    }

    private static float computeSpan(MotionEvent ev) {
        final float dx = ev.getX(0) - ev.getX(1);
        final float dy = ev.getY(0) - ev.getY(1);
        return (float) Math.hypot(dx, dy);
    }

    private void launchParallelSpace() {
        Intent intent = new Intent(ACTION_PARALLEL_SPACE_OPEN)
                .setPackage(PARALLEL_SPACE_PACKAGE);
        try {
            mLauncher.startActivity(intent);
        } catch (ActivityNotFoundException | SecurityException ignored) {
        }
    }

    private static boolean isParallelSpaceEnabled(Context context) {
        try {
            return Settings.Secure.getInt(
                    context.getContentResolver(), PARALLEL_SPACE_SETTING_ENABLED, 0) == 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    private void reset() {
        mTracking = false;
        mTriggered = false;
        mStartSpan = 0f;
    }
}
