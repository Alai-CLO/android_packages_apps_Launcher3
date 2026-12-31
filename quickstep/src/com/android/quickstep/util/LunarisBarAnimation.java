/*
 * Copyright (C) 2024-2026 Lunaris AOSP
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

package com.android.quickstep.util;

import static android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;

import android.animation.ValueAnimator;
import android.content.ComponentName;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.RemoteAnimationTarget;
import android.view.View;
import android.view.animation.PathInterpolator;

import androidx.annotation.Nullable;

import com.android.launcher3.DeviceProfile;
import com.android.launcher3.uioverrides.QuickstepLauncher;
import com.android.quickstep.SystemUiProxy;

public final class LunarisBarAnimation {
    // Extracted from OplusLauncher CapsuleAnimationConstant$Animation & CapsuleWarpEffectHandler.
    private static final PathInterpolator CAPSULE_CROP_INTERPOLATOR =
            new PathInterpolator(0.42f, 0f, 0.58f, 1f);
    private static final float CROP_START_PROGRESS = 0.90f;
    private static final float LEAN_HEIGHT_RATIO = 0.6667f;
    private static final float MAX_LEAN_DEGREES = 18f;
    private static final float MAX_SWIPE_VELOCITY_PX_PER_MS = 20f;
    private static final float VELOCITY_REACH_MS = 120f;

    private LunarisBarAnimation() {}

    @Nullable
    public static RectF getTarget(QuickstepLauncher launcher, RemoteAnimationTarget target) {
        return getTarget(launcher, launcher.getDragLayer(), launcher.getDeviceProfile(), target);
    }

    @Nullable
    public static RectF getTarget(Context context, @Nullable View animationRoot,
            DeviceProfile deviceProfile, @Nullable RemoteAnimationTarget target) {
        if (target == null || target.taskInfo == null
                || target.isTranslucent || target.rotationChange != 0
                || !ValueAnimator.areAnimatorsEnabled()
                || deviceProfile.getDeviceProperties().isTablet()
                || target.windowConfiguration.getWindowingMode() != WINDOWING_MODE_FULLSCREEN
                || target.windowConfiguration.getActivityType() != ACTIVITY_TYPE_STANDARD
                || target.taskInfo.topActivity == null
                || (target.taskInfo.pictureInPictureParams != null
                        && target.taskInfo.pictureInPictureParams.isAutoEnterEnabled())) {
            return null;
        }
        Display display = animationRoot != null ? animationRoot.getDisplay() : null;
        if (display == null) {
            DisplayManager displays = context.getSystemService(DisplayManager.class);
            display = displays != null ? displays.getDisplay(target.taskInfo.displayId) : null;
        }
        if (display == null || target.taskInfo.displayId != display.getDisplayId()) return null;

        Rect bounds = queryTarget(context, target, display, target.taskInfo.topActivity);
        ComponentName baseActivity = target.taskInfo.baseActivity;
        if (bounds == null && baseActivity != null
                && !baseActivity.getPackageName().equals(
                        target.taskInfo.topActivity.getPackageName())) {
            bounds = queryTarget(context, target, display, baseActivity);
        }
        if (bounds == null || bounds.isEmpty()) return null;
        RectF result = new RectF(bounds);
        if (animationRoot != null && animationRoot.isAttachedToWindow()) {
            int[] location = new int[2];
            animationRoot.getLocationOnScreen(location);
            result.offset(-location[0], -location[1]);
        }
        return result;
    }

    @Nullable
    private static Rect queryTarget(Context context, RemoteAnimationTarget target, Display display,
            ComponentName activity) {
        return SystemUiProxy.INSTANCE.get(context).getLunarisBarTarget(
                activity.getPackageName(), target.taskInfo.userId, display.getDisplayId(),
                display.getRotation());
    }

    public static float getWindowAlpha(float progress) {
        if (progress <= 0.86f) return 1f;
        if (progress >= 0.995f) return 0f;
        float p = (progress - 0.86f) / 0.135f;
        return 1f - p * p * (3f - 2f * p);
    }

    public static float getCornerRadius(float startRadius, float endRadius, float progress) {
        float p = Math.max(0f, Math.min(1f, progress));
        return startRadius + p * (endRadius - startRadius);
    }

    public static float computeTargetRotation(RectF startRect, RectF targetRect,
            PointF velocityPxPerMs, int screenWidth) {
        float vx = Math.max(-MAX_SWIPE_VELOCITY_PX_PER_MS,
                Math.min(MAX_SWIPE_VELOCITY_PX_PER_MS, velocityPxPerMs.x));
        float deltaX = startRect.centerX() - targetRect.centerX();
        float combinedX = deltaX + vx * VELOCITY_REACH_MS;
        float sign = combinedX >= 0f ? 1f : -1f;
        float halfWidth = Math.max(1f, screenWidth * 0.5f);
        float ratio = Math.min(Math.abs(combinedX) / halfWidth, 1f);
        return -sign * MAX_LEAN_DEGREES * ratio;
    }

    public static void applyWindowLean(Matrix matrix, RectF windowRect, float progress,
            float targetRotationDeg, int screenHeight) {
        if (targetRotationDeg == 0f || screenHeight <= 0
                || windowRect.bottom > screenHeight * LEAN_HEIGHT_RATIO) {
            return;
        }
        float p = Math.max(0f, Math.min(1f, progress));
        float straighten = 1f;
        if (p > 0.80f) {
            float t = (p - 0.80f) / 0.20f;
            straighten = 1f - t * t * (3f - 2f * t);
        }
        float rotDeg = targetRotationDeg * p * straighten;
        float skewProgress = p < 0.70f ? p / 0.70f : 1f;
        float skewX = -(rotDeg / 90f) * skewProgress;
        float cx = windowRect.centerX();
        float cy = windowRect.centerY();
        matrix.postRotate(rotDeg, cx, cy);
        matrix.postSkew(skewX, 0f, cx, cy);
    }

    public static void computeCropRect(RectF sourceCrop, RectF targetRect, float progress,
            Rect outCrop) {
        float p = progress < CROP_START_PROGRESS ? 0f
                : Math.min(1f, (progress - CROP_START_PROGRESS) / (1f - CROP_START_PROGRESS));
        float eased = CAPSULE_CROP_INTERPOLATOR.getInterpolation(p);
        float targetCropW = sourceCrop.width();
        float targetCropH = sourceCrop.height();
        if (sourceCrop.height() >= sourceCrop.width()) {
            float targetAspect = targetRect.width() > 0f
                    ? targetRect.height() / targetRect.width() : 1f;
            targetCropH = Math.min(sourceCrop.height(), targetCropW * targetAspect);
        } else {
            float targetAspect = targetRect.height() > 0f
                    ? targetRect.width() / targetRect.height() : 1f;
            targetCropW = Math.min(sourceCrop.width(), targetCropH * targetAspect);
        }
        float dx = (sourceCrop.width() - targetCropW) * 0.5f * eased;
        float dy = (sourceCrop.height() - targetCropH) * 0.5f * eased;
        outCrop.set(
                Math.round(sourceCrop.left + dx),
                Math.round(sourceCrop.top + dy),
                Math.round(sourceCrop.right - dx),
                Math.round(sourceCrop.bottom - dy));
    }
}
