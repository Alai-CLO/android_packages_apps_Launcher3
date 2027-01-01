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

import androidx.annotation.Nullable;

import com.android.launcher3.DeviceProfile;
import com.android.launcher3.uioverrides.QuickstepLauncher;
import com.android.quickstep.SystemUiProxy;

public final class LunarisBarAnimation {
    // Match natural portrait proportion early, then tuck smoothly into the capsule pill height.
    private static final float WIDTH_SHRINK_EXPONENT = 1.85f;
    private static final float HEIGHT_LATE_SHRINK_EXPONENT = 2.60f;
    private static final float HEIGHT_TUCK_START = 0.42f;
    private static final float HEIGHT_TUCK_END = 0.90f;
    private static final float SQUIRCLE_RADIUS_RATIO = 0.36f;
    private static final float SQUIRCLE_RADIUS_END_PROGRESS = 0.70f;
    private static final float PILL_RADIUS_START_PROGRESS = 0.60f;
    private static final float PILL_RADIUS_END_PROGRESS = 0.92f;
    private static final float ALPHA_FADE_START = 0.74f;
    private static final float ALPHA_FADE_END = 0.94f;
    private static final float ALPHA_SAFETY_START = 0.92f;
    private static final float ALPHA_SAFETY_END = 0.985f;
    private static final float ALPHA_OVERLAP_START = 0.68f;
    private static final float ALPHA_OVERLAP_END = 0.90f;
    private static final float ALPHA_PROXIMITY_FAR_MULT = 1.4f;
    private static final float ALPHA_PROXIMITY_NEAR_MULT = 0.4f;
    // Anchor portrait crop to the top edge so app headers stay unclipped into the capsule.
    private static final float PORTRAIT_CROP_ANCHOR_Y = 0f;
    private static final float LEAN_END_PROGRESS = 0.72f;
    private static final float MAX_LEAN_DEGREES = 0f;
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

    private static float clamp01(float value) {
        return Math.max(0f, Math.min(1f, value));
    }

    private static float smoothStep(float edge0, float edge1, float x) {
        float t = clamp01((x - edge0) / (edge1 - edge0));
        return t * t * (3f - 2f * t);
    }

    public static float getWidthProgress(float progress) {
        float p = clamp01(progress);
        return 1f - (float) Math.pow(1f - p, WIDTH_SHRINK_EXPONENT);
    }

    public static float getHeightProgress(float progress) {
        float p = clamp01(progress);
        float base = getWidthProgress(p);
        float late = 1f - (float) Math.pow(1f - p, HEIGHT_LATE_SHRINK_EXPONENT);
        float t = smoothStep(HEIGHT_TUCK_START, HEIGHT_TUCK_END, p);
        return base + (late - base) * t;
    }

    public static float getWindowAlpha(float progress) {
        if (progress <= ALPHA_FADE_START) return 1f;
        if (progress >= ALPHA_SAFETY_END) return 0f;
        float baseFade = smoothStep(ALPHA_FADE_START, ALPHA_FADE_END, progress);
        float endFade = smoothStep(ALPHA_SAFETY_START, ALPHA_SAFETY_END, progress);
        return Math.max(0f, 1f - Math.max(baseFade, endFade));
    }

    public static float getWindowAlpha(float progress, @Nullable RectF currentRect,
            @Nullable RectF targetRect) {
        float baseAlpha = getWindowAlpha(progress);
        if (currentRect == null || targetRect == null || targetRect.isEmpty()) {
            return baseAlpha;
        }
        float targetH = Math.max(1f, targetRect.height());
        float dy = Math.abs(currentRect.centerY() - targetRect.centerY());
        float proximity = 1f - smoothStep(
                targetH * ALPHA_PROXIMITY_NEAR_MULT, targetH * ALPHA_PROXIMITY_FAR_MULT, dy);
        float overlapFade = smoothStep(ALPHA_OVERLAP_START, ALPHA_OVERLAP_END, progress)
                * proximity;
        return Math.max(0f, Math.min(baseAlpha, 1f - overlapFade));
    }

    public static float getCornerRadius(float startRadius, float endRadius, float progress) {
        float p = clamp01(progress);
        return startRadius + p * (endRadius - startRadius);
    }

    public static float getCornerRadius(float startRadius, RectF currentRect, float progress) {
        float p = clamp01(progress);
        float minSide = Math.min(currentRect.width(), currentRect.height());
        float halfMin = minSide * 0.5f;
        float maxRatio = SQUIRCLE_RADIUS_RATIO
                + (0.50f - SQUIRCLE_RADIUS_RATIO)
                        * smoothStep(PILL_RADIUS_START_PROGRESS, PILL_RADIUS_END_PROGRESS, p);
        float targetRadius = Math.min(halfMin, minSide * maxRatio);
        float t = smoothStep(0f, SQUIRCLE_RADIUS_END_PROGRESS, p);
        float radius = startRadius + (targetRadius - startRadius) * t;
        return Math.max(0f, Math.min(radius, halfMin));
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
        if (targetRotationDeg == 0f || progress <= 0f || progress >= LEAN_END_PROGRESS) {
            return;
        }
        float t = progress / LEAN_END_PROGRESS;
        float rotDeg = targetRotationDeg * (float) Math.sin(Math.PI * t);
        matrix.postRotate(rotDeg, windowRect.centerX(), windowRect.centerY());
    }

    public static float computeCenterCrop(RectF sourceCrop, RectF targetRect, Rect outCrop,
            Matrix outMatrix) {
        float sourceW = Math.max(1f, sourceCrop.width());
        float sourceH = Math.max(1f, sourceCrop.height());
        float scale = Math.max(targetRect.width() / sourceW, targetRect.height() / sourceH);
        scale = Math.max(0.001f, Math.min(scale, 1f));
        float unscaledW = Math.min(sourceW, targetRect.width() / scale);
        float unscaledH = Math.min(sourceH, targetRect.height() / scale);
        float cropLeft = sourceCrop.centerX() - unscaledW * 0.5f;
        float anchorY = sourceH >= sourceW ? PORTRAIT_CROP_ANCHOR_Y : 0.5f;
        float cropTop = sourceCrop.top + (sourceH - unscaledH) * anchorY;
        cropTop = Math.max(sourceCrop.top, Math.min(cropTop, sourceCrop.bottom - unscaledH));
        outCrop.set(
                Math.round(cropLeft),
                Math.round(cropTop),
                Math.round(cropLeft + unscaledW),
                Math.round(cropTop + unscaledH));
        outMatrix.setScale(scale, scale);
        outMatrix.postTranslate(
                targetRect.centerX() - outCrop.exactCenterX() * scale,
                targetRect.centerY() - outCrop.exactCenterY() * scale);
        return scale;
    }
}
