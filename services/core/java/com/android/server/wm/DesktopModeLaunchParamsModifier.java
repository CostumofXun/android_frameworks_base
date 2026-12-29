/*
 * Copyright (C) 2022 The Android Open Source Project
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

package com.android.server.wm;

import static android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD;
import static android.app.WindowConfiguration.ACTIVITY_TYPE_UNDEFINED;
import static android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM;
import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED;
import static android.content.Intent.FLAG_ACTIVITY_CLEAR_TASK;
import static android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK;
import static android.content.pm.ActivityInfo.LAUNCH_SINGLE_INSTANCE;
import static android.content.pm.ActivityInfo.LAUNCH_SINGLE_INSTANCE_PER_TASK;
import static android.content.pm.ActivityInfo.LAUNCH_SINGLE_TASK;

import static com.android.server.wm.DesktopModeHelper.canEnterDesktopMode;
import static com.android.server.wm.LaunchParamsUtil.getPreferredLaunchTaskDisplayArea;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.WindowConfiguration;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Rect;
import android.provider.Settings;
import android.util.Slog;
import android.view.Display;
import android.window.DesktopExperienceFlags;

import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.policy.DesktopModeCompatPolicy;
import com.android.server.wm.LaunchParamsController.DefaultLaunchParamsModifier;
import com.android.window.flags.Flags;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The class that defines default launch params for tasks in desktop mode
 */
class DesktopModeLaunchParamsModifier extends DefaultLaunchParamsModifier {
    private static final String ACTION_DRAG_DROP_VIEW =
            "org.chromium.chrome.browser.dragdrop.action.VIEW";
    private static final String CATEGORY_STANDALONE_FREEFORM =
            "com.libremobileos.sidebar.category.STANDALONE_FREEFORM";

    @NonNull
    private final Context mContext;
    @NonNull
    private final ActivityTaskSupervisor mSupervisor;

    @NonNull
    private final DesktopModeCompatPolicy mDesktopModeCompatPolicy;

    private static final String TAG = "DesktopModeLaunchParamsModifier";

    DesktopModeLaunchParamsModifier(@NonNull Context context,
            @NonNull ActivityTaskSupervisor supervisor,
            @NonNull DesktopModeCompatPolicy desktopCompatModePolicy) {
        mContext = context;
        mSupervisor = supervisor;
        mDesktopModeCompatPolicy = desktopCompatModePolicy;
    }

    @Override
    public int onCalculate(@Nullable Task task, @Nullable ActivityInfo.WindowLayout layout,
            @Nullable ActivityRecord activity, @Nullable ActivityRecord source,
            @Nullable ActivityOptions options, @Nullable ActivityStarter.Request request, int phase,
            @NonNull LaunchParamsController.LaunchParams currentParams,
            @NonNull LaunchParamsController.LaunchParams outParams) {

        initLogBuilder("DesktopModeLaunchParamsModifier", phase, task, activity);
        int result = calculate(task, layout, activity, source, options, request, phase,
                currentParams, outParams);
        if (outParams.mWindowingMode == WINDOWING_MODE_FULLSCREEN) {
            outParams.mIsTaskMoveDisallowed = true;
        }
        mResult = result;
        outputLog();
        return result;
    }

    private int calculate(@Nullable Task task, @Nullable ActivityInfo.WindowLayout layout,
            @Nullable ActivityRecord activity, @Nullable ActivityRecord source,
            @Nullable ActivityOptions options, @Nullable ActivityStarter.Request request, int phase,
            @NonNull LaunchParamsController.LaunchParams currentParams,
            @NonNull LaunchParamsController.LaunchParams outParams) {

        if (!canEnterDesktopMode(mContext)) {
            appendLog("desktop mode is not enabled, skipping");
            return RESULT_SKIP;
        }

        // Determine the suggested display area to launch the activity/task.
        final TaskDisplayArea suggestedDisplayArea = getPreferredLaunchTaskDisplayArea(mSupervisor,
                task, options, source, currentParams, activity, request, this::appendLog);
        outParams.mPreferredTaskDisplayArea = suggestedDisplayArea;
        final DisplayContent display = suggestedDisplayArea.mDisplayContent;
        appendLog("display-id=" + display.getDisplayId()
                + " task-display-area-windowing-mode=" + suggestedDisplayArea.getWindowingMode()
                + " suggested-display-area=" + suggestedDisplayArea);

        if (!isDesktopModeSupportedOnDisplay(display)) {
            appendLog("desktop mode is not supported on displayId=" + display.getDisplayId());
            return RESULT_SKIP;
        }

        boolean hasLaunchWindowingMode = false;
        final int userId = activity != null ? activity.mUserId
                : (task != null ? task.mUserId : ActivityManager.getCurrentUser());
        final boolean desktopModeForced = display.getDisplayId() == Display.DEFAULT_DISPLAY
                && isDesktopModeSettingEnabled(userId);
        final boolean inDesktopMode = suggestedDisplayArea.inFreeformWindowingMode()
                || suggestedDisplayArea.getTopMostVisibleFreeformActivity() != null
                || desktopModeForced;
        appendLog("inDesktopMode=" + inDesktopMode + " forced=" + desktopModeForced);
        final boolean isStandaloneFreeform = isStandaloneFreeformLaunch(task, activity, request);
        final boolean isExemptFromDesktop = isExemptFromDesktopForPolicy(
                activity, task, request, userId);
        final boolean hardExempt = isHardExemptFromDesktop(activity, task, request, userId);
        if (task == null && (isRequestingFreeformWindowMode(null, options) || inDesktopMode)) {
            if (activity != null && !isStandaloneFreeform) {
                if (isExemptFromDesktop) {
                    appendLog("activity exempt from desktop (policy/overlay/assistant), fullscreen");
                    outParams.mWindowingMode = WINDOWING_MODE_FULLSCREEN;
                    return RESULT_DONE;
                }
                if (!desktopModeForced && mDesktopModeCompatPolicy.isPackageLaunchInFullscreen(
                        activity.mActivityComponent)) {
                    appendLog("force-launch-in-fullscreen-by-allowlist");
                    outParams.mWindowingMode = WINDOWING_MODE_FULLSCREEN;
                    return RESULT_DONE;
                }
                if (desktopModeForced) {
                    outParams.mWindowingMode = WINDOWING_MODE_FREEFORM;
                    appendLog("forced-desktop-freeform");
                    return RESULT_DONE;
                }
            }
            if (options != null) {
                final int windowingMode = options.getLaunchWindowingMode();
                if (windowingMode == WINDOWING_MODE_FREEFORM) {
                    // Launching freeform in desktop but not ready to resolve bounds since task is
                    // null, return RESULT_DONE to prevent other modifiers from setting bounds.
                    outParams.mWindowingMode = windowingMode;
                    appendLog("launch-freeform");
                    return RESULT_DONE;
                }
            }
        }

        final int desktopFirstOverrideWindowingMode = getWindowingModeForDesktopFirstPolicy(task,
                source, options, suggestedDisplayArea);
        if (desktopFirstOverrideWindowingMode != WINDOWING_MODE_UNDEFINED) {
            outParams.mWindowingMode = desktopFirstOverrideWindowingMode;
            if (task == null) {
                // Windowing mode is resolved by desktop-first policy but not ready to resolve
                // bounds since task is null, return RESULT_DONE to prevent other modifiers from
                // overwriting the params.
                return RESULT_DONE;
            }
            if (outParams.mWindowingMode == WINDOWING_MODE_FULLSCREEN) {
                // The desktop-first policy decides to use WINDOWING_MODE_FULLSCREEN with intention,
                // return RESULT_DONE to prevent other modifiers from overwriting the params.
                return RESULT_DONE;
            }
            hasLaunchWindowingMode = true;
        }

        if (task == null || !task.isAttached()) {
            appendLog("task null, skipping");
            return RESULT_SKIP;
        }

        if (!isEnteringDesktopMode(task, source, options, suggestedDisplayArea)) {
            appendLog("not entering desktop mode, skipping");
            if (currentParams.mWindowingMode == WINDOWING_MODE_FREEFORM) {
                appendLog("clearing freeform windowing mode from current params");
                outParams.mWindowingMode = WINDOWING_MODE_UNDEFINED;
                return RESULT_CONTINUE;
            }
            return RESULT_SKIP;
        }

        boolean requestFullscreen = options != null
                && options.getLaunchWindowingMode() == WINDOWING_MODE_FULLSCREEN;
        if (requestFullscreen && (!desktopModeForced || isExemptFromDesktop || hardExempt)) {
            appendLog("respecting fullscreen activity option");
            outParams.mWindowingMode = WINDOWING_MODE_FULLSCREEN;
            return RESULT_DONE;
        }
        if (requestFullscreen && desktopModeForced && !isExemptFromDesktop && !hardExempt) {
            requestFullscreen = false;
            outParams.mWindowingMode = WINDOWING_MODE_FREEFORM;
            hasLaunchWindowingMode = true;
            appendLog("overriding fullscreen option to freeform while desktop mode forced");
        }

        // If activity is null attempt to use task top activity if available.
        final ActivityRecord targetActivity = activity != null ? activity
                : task.getTopMostActivity();

        if (targetActivity != null && !isStandaloneFreeform) {
            if (isExemptFromDesktopForPolicy(targetActivity, task, request, userId)) {
                appendLog("activity exempt from desktop (policy/overlay/assistant), fullscreen");
                outParams.mWindowingMode = WINDOWING_MODE_FULLSCREEN;
                return RESULT_DONE;
            }
            if (!desktopModeForced && mDesktopModeCompatPolicy.isPackageLaunchInFullscreen(
                    targetActivity.mActivityComponent)) {
                appendLog("force-launch-in-fullscreen-by-allowlist");
                outParams.mWindowingMode = WINDOWING_MODE_FULLSCREEN;
                return RESULT_DONE;
            }
        }

        final Task organizerTask = task.getCreatedByOrganizerTask();
        // If task is already launched, check if organizer task matches the target display.
        final boolean inDesktopFirstContainer =
                suggestedDisplayArea.inFreeformWindowingMode() || (
                        organizerTask != null
                                && organizerTask.inFreeformWindowingMode()
                                && organizerTask.getDisplayId() == display.getDisplayId());
        // In multiple desks, freeform tasks are always children of a root task controlled
        // by DesksOrganizer, so don't skip resolving freeform bounds.
        if (organizerTask != null && !inDesktopFirstContainer) {
            appendLog("has created-by-organizer-task, skipping");
            return RESULT_SKIP;
        }

        if (!task.isActivityTypeStandardOrUndefined()) {
            appendLog("not standard or undefined activity type, skipping");
            return RESULT_SKIP;
        }

        boolean isFullscreenInDeskTask = inDesktopFirstContainer && requestFullscreen;
        if (source != null && source.getTask() != null) {
            final Task sourceTask = source.getTask();
            // Don't explicitly set to freeform if task is launching in full-screen in desktop-first
            // container, as it should already inherit freeform by default if undefined.
            requestFullscreen |= task.getWindowingMode() == WINDOWING_MODE_FULLSCREEN;
            if (Flags.enableDesktopFirstExemptedSourceBugfix() && hasLaunchWindowingMode
                    && outParams.mWindowingMode != WINDOWING_MODE_FULLSCREEN) {
                // The windowing mode is already resolved to non-fullscreen by other policy.
                requestFullscreen = false;
            }
            isFullscreenInDeskTask = inDesktopFirstContainer && requestFullscreen;
            if (isEnteringDesktopMode(
                    sourceTask,
                    source,
                    options,
                    suggestedDisplayArea)
                    && !isFullscreenInDeskTask) {
                // If trampoline source is not freeform but we are entering or in desktop mode,
                // ignore the source windowing mode and set the windowing mode to freeform.
                outParams.mWindowingMode = WINDOWING_MODE_FREEFORM;
                appendLog("freeform window mode applied to task trampoline");
                if (persisitSourceBoundsForTabTearingTrampoline(source, activity)) {
                    outParams.mBounds.set(sourceTask.getBounds());
                    return RESULT_DONE;
                }
            } else if (desktopModeForced && !isExemptFromDesktop && !hardExempt) {
                // Never inherit fullscreen from Home/Recents/Assistant source tasks while pinned
                // Desktop Mode is ON and all desk windows happen to be minimized.
                outParams.mWindowingMode = WINDOWING_MODE_FREEFORM;
                appendLog("forced-desktop-freeform-over-source");
            } else {
                // In Proto2, trampoline task launches of an existing background task can result in
                // the previous windowing mode to be restored even if the desktop mode state has
                // changed. Let task launches inherit the windowing mode from the source task if
                // available, which should have the desired windowing mode set by WM Shell.
                // See b/286929122.
                outParams.mWindowingMode = sourceTask.getWindowingMode();
                appendLog("inherit-from-source=" + outParams.mWindowingMode);
            }
            hasLaunchWindowingMode = true;
        }

        if (isFullscreenInDeskTask) {
            // Return early to prevent freeform bounds always being set in multi-desk mode for
            // fullscreen tasks. Tasks should inherit from parent bounds.
            appendLog("launch-in-fullscreen");
            return RESULT_DONE;
        }

        if (phase == PHASE_WINDOWING_MODE) {
            return RESULT_DONE;
        }

        if ((options == null || options.getLaunchBounds() == null) && task.hasOverrideBounds()) {
            final Rect overrideTaskBounds = task.getRequestedOverrideBounds();
            if (areTaskBoundsValidForDisplay(overrideTaskBounds, display, desktopModeForced)) {
                // We are in desktop, return result done to prevent other modifiers from
                // modifying exiting task bounds or resolved windowing mode.
                outParams.mBounds.set(overrideTaskBounds);
                appendLog("task-has-override-bounds=" + overrideTaskBounds);
                return RESULT_DONE;
            }
        }

        ActivityRecord topVisibleFreeformActivity =
                task.getDisplayContent().getTopMostVisibleFreeformActivity();
        final Rect inheritedBounds = getInheritedExistingTaskBounds(source,
                topVisibleFreeformActivity, targetActivity, task);
        // A trampoline that ran in full screen, as one exempt from desktop windowing, has the
        // display's bounds: a window opened with them is pushed below the status bar and runs
        // past the taskbar and the screen's bottom edge, and its restore size keeps them (#648).
        if (inheritedBounds != null
                && !areTaskBoundsValidForDisplay(inheritedBounds, display, desktopModeForced)) {
            appendLog("not inheriting bounds outside the stable bounds=" + inheritedBounds);
        } else if (inheritedBounds != null) {
            appendLog("inheriting bounds from existing closing instance");
            outParams.mBounds.set(inheritedBounds);
            appendLog("final desktop mode task bounds set to " + outParams.mBounds);
            // Return result done to prevent other modifiers from changing or cascading bounds.
            return RESULT_DONE;
        }

        DesktopModeBoundsCalculator.updateInitialBounds(task, layout, targetActivity, options,
                display, outParams, this::appendLog);
        appendLog("final desktop mode task bounds set to " + outParams.mBounds);
        if (options != null && options.getFlexibleLaunchSize()) {
            // Return result done to prevent other modifiers from respecting option bounds and
            // applying further cascading. Since other modifiers are being skipped in this case,
            // this modifier is now also responsible to respecting the options launch windowing
            // mode.
            outParams.mWindowingMode = options.getLaunchWindowingMode();
            appendLog("inherit-options=" + options.getLaunchWindowingMode());
            return RESULT_DONE;
        }
        if (hasLaunchWindowingMode) {
            return RESULT_DONE;
        }
        return RESULT_CONTINUE;
    }

    /**
     * Returns true if a task is entering desktop mode, due to its windowing mode being freeform or
     * if there exists other freeform tasks on the display.
     */
    @VisibleForTesting
    boolean isEnteringDesktopMode(
            @NonNull Task task,
            @Nullable ActivityRecord source,
            @Nullable ActivityOptions options,
            @NonNull TaskDisplayArea taskDisplayArea) {
        if (isRequestingFreeformWindowMode(task, options)) {
            // It's launching in freeform without any modifications.
            return true;
        }

        if (!checkSourceWindowModesCompatible(task, options)) {
            // It's launching in incompatible mode.
            return false;
        }

        if (getWindowingModeForDesktopFirstPolicy(task, source, options, taskDisplayArea)
                == WINDOWING_MODE_FREEFORM) {
            // It's a target of desktop-first policy.
            return true;
        }

        if (DesktopExperienceFlags.ENABLE_DESKTOP_FIRST_POLICY_IN_LPM.isTrue()
                && taskDisplayArea.inFreeformWindowingMode()) {
            // The display is in desktop-first mode but non-freeform mode is requested.
            return false;
        }

        //  As freeform tasks cannot exist outside of desktop mode, it is safe to assume if
        //  freeform tasks are visible we are in desktop mode and as a result any launching
        //  activity will also enter desktop mode. On this same relationship, we can also assume
        //  if there are not visible freeform tasks but a freeform activity is now launching, it
        //  will force the device into desktop mode.
        final boolean isForced =
                taskDisplayArea.mDisplayContent.getDisplayId() == Display.DEFAULT_DISPLAY
                        && isDesktopModeSettingEnabled(task.mUserId);
        if (isForced && task.isActivityTypeStandardOrUndefined()
                && !isExemptFromDesktopForPolicy(null, task, null, task.mUserId)) {
            return true;
        }
        final Task visibleFreeformTask = task.getDisplayContent().getTask(
                t -> t.inFreeformWindowingMode() && t.isVisibleRequested() && !t.isAlwaysOnTop());
        return visibleFreeformTask != null;
    }

    private boolean isDesktopModeSettingEnabled(int userId) {
        return Settings.Secure.getIntForUser(
                mContext.getContentResolver(), "desktop_mode_enabled", 0, userId) == 1;
    }

    /**
     * Validates whether an activity/task must stay out of freeform desktop windowing: honors
     * AOSP's {@link DesktopModeCompatPolicy#isTopActivityExemptFromDesktopWindowing} (including
     * privileged/platform/SYSTEM_ALERT_WINDOW transparent overlays) plus Assistant, VoiceInteraction,
     * Circle to Search, and Gemini Floaty overlay entrypoints.
     */
    private boolean isExemptFromDesktopForPolicy(@Nullable ActivityRecord activity,
            @Nullable Task task, @Nullable ActivityStarter.Request request, int userId) {
        if (isHardExemptFromDesktop(activity, task, request, userId)) {
            return true;
        }
        final ActivityRecord target = activity != null ? activity
                : (task != null ? task.getTopMostActivity() : null);
        if (target == null) return false;
        final boolean isActivityStackTransparent;
        final int numActivities;
        if (task != null) {
            final AtomicBoolean hasOpaque = new AtomicBoolean(false);
            final AtomicInteger count = new AtomicInteger(
                    activity != null && activity.getTask() != task ? 1 : 0);
            task.forAllActivities(r -> {
                if (r.occludesParent()) {
                    hasOpaque.set(true);
                }
                count.incrementAndGet();
            });
            isActivityStackTransparent = !hasOpaque.get() && !target.occludesParent();
            numActivities = count.get() > 0 ? count.get() : 1;
        } else {
            isActivityStackTransparent = !target.occludesParent();
            numActivities = 1;
        }
        if (mDesktopModeCompatPolicy.isTopActivityExemptFromDesktopWindowing(
                target.mActivityComponent, target.isNoDisplay(),
                isActivityStackTransparent, numActivities, userId,
                target.info, target.getActivityType())) {
            return true;
        }
        if (task != null && task.realActivity != null
                && !Objects.equals(task.realActivity, target.mActivityComponent)
                && isAssistantOrContextualSearchComponent(
                        task.realActivity, task.getBaseIntent(), isActivityStackTransparent,
                        userId)) {
            return true;
        }
        return false;
    }

    private boolean isHardExemptFromDesktop(@Nullable ActivityRecord activity,
            @Nullable Task task, @Nullable ActivityStarter.Request request, int userId) {
        final ActivityRecord target = activity != null ? activity
                : (task != null ? task.getTopMostActivity() : null);
        if (target == null) return false;
        final int activityType = target.getActivityType() != ACTIVITY_TYPE_UNDEFINED
                ? target.getActivityType()
                : (task != null ? task.getActivityType() : ACTIVITY_TYPE_UNDEFINED);
        if (target.isNoDisplay()
                || (activityType != ACTIVITY_TYPE_STANDARD
                        && activityType != ACTIVITY_TYPE_UNDEFINED)) {
            return true;
        }
        final ComponentName comp = target.mActivityComponent;
        final String pkg = comp != null ? comp.getPackageName() : null;
        if (pkg == null || "com.android.systemui".equals(pkg)) return true;
        if (mDesktopModeCompatPolicy.isPartOfDefaultHomePackageOrNoHomeAvailable(
                pkg, userId, comp.getClassName())) {
            return true;
        }
        final Intent intent = (request != null && request.intent != null)
                ? request.intent
                : (target.intent != null ? target.intent
                        : (task != null ? task.getBaseIntent() : null));
        return isAssistantOrContextualSearchComponent(comp, intent, !target.occludesParent(),
                userId);
    }

    private boolean isAssistantOrContextualSearchComponent(@Nullable ComponentName comp,
            @Nullable Intent intent, boolean isTransparent, int userId) {
        if (intent != null) {
            final String action = intent.getAction();
            if (Intent.ACTION_ASSIST.equals(action)
                    || Intent.ACTION_VOICE_COMMAND.equals(action)
                    || "android.app.contextualsearch.action.LAUNCH_CONTEXTUAL_SEARCH".equals(action)
                    || "com.android.contextualsearch.LAUNCH".equals(action)
                    || "com.android.contextualsearch.LAUNCH_EXTERNAL_APP".equals(action)
                    || "com.google.android.googlequicksearchbox.TEXT_ASSIST".equals(action)
                    || "com.google.android.apps.gsa.staticplugins.opa.action.START_OPA"
                            .equals(action)) {
                return true;
            }
        }
        if (comp == null) return false;
        final String pkg = comp.getPackageName();
        final String cls = comp.getClassName();
        if ("com.google.android.contextualsearch".equals(pkg)) {
            return true;
        }
        if (cls != null && (cls.contains(".contextualsearch.")
                || cls.contains(".omnient.host.")
                || cls.contains(".voiceinteraction.")
                || cls.endsWith(".FloatyActivity")
                || cls.endsWith(".OpaActivity")
                || cls.endsWith(".OmniActivity")
                || cls.endsWith(".ContextualSearchServiceEntrypoint")
                || cls.endsWith(".ContextualSearchEntrypoint")
                || cls.endsWith(".ContextualSearchHelperEntrypoint")
                || cls.endsWith(".ExternalAppEntrypoint"))) {
            return true;
        }
        if (isTransparent && pkg != null) {
            final String assistantPkg = extractPackageName(Settings.Secure.getStringForUser(
                    mContext.getContentResolver(), Settings.Secure.ASSISTANT, userId));
            final String voicePkg = extractPackageName(Settings.Secure.getStringForUser(
                    mContext.getContentResolver(), Settings.Secure.VOICE_INTERACTION_SERVICE,
                    userId));
            if (pkg.equals(assistantPkg) || pkg.equals(voicePkg)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static String extractPackageName(@Nullable String componentStr) {
        if (componentStr == null || componentStr.isEmpty()) return null;
        final ComponentName cn = ComponentName.unflattenFromString(componentStr);
        return cn != null ? cn.getPackageName() : componentStr;
    }

    private static boolean isStandaloneFreeformLaunch(
            @Nullable Task task,
            @Nullable ActivityRecord activity,
            @Nullable ActivityStarter.Request request) {
        if (request != null && request.intent != null
                && request.intent.hasCategory(CATEGORY_STANDALONE_FREEFORM)) {
            return true;
        }
        if (activity != null && activity.intent != null
                && activity.intent.hasCategory(CATEGORY_STANDALONE_FREEFORM)) {
            return true;
        }
        return task != null && task.getBaseIntent() != null
                && task.getBaseIntent().hasCategory(CATEGORY_STANDALONE_FREEFORM);
    }

    /**
     * Return {@code true} if a given display can host a desktop mode session.
     */
    @VisibleForTesting
    boolean isDesktopModeSupportedOnDisplay(@NonNull DisplayContent display) {
        if (!DesktopModeHelper.shouldEnforceDeviceRestrictions()) return true;
        if (display.getDisplay().getType() == Display.TYPE_INTERNAL) {
            return DesktopModeHelper.canInternalDisplayHostDesktops(mContext);
        }
        return display.isEligibleForDesktopMode();
    }

    private boolean isRequestingFreeformWindowMode(
            @Nullable Task task,
            @Nullable ActivityOptions options) {
        return (task != null && task.inFreeformWindowingMode())
                || (options != null && options.getLaunchWindowingMode() == WINDOWING_MODE_FREEFORM);
    }

    /**
     * Returns the override windowing mode according to the desktop-first policy. Returns
     * WINDOWING_MODE_UNDEFINED if the policy is not applied.
     */
    private int getWindowingModeForDesktopFirstPolicy(
            @Nullable Task task,
            @Nullable ActivityRecord source,
            @Nullable ActivityOptions options,
            @NonNull TaskDisplayArea taskDisplayArea) {
        if (!DesktopExperienceFlags.ENABLE_DESKTOP_FIRST_POLICY_IN_LPM.isTrue()) {
            return WINDOWING_MODE_UNDEFINED;
        }

        if (!taskDisplayArea.inFreeformWindowingMode()) {
            // The display is in touch-first mode.
            return WINDOWING_MODE_UNDEFINED;
        }

        if (!checkSourceWindowModesCompatible(task, options)) {
            // The task is launching in incompatible mode (e.g., PIP).
            appendLog("desktop-first-but-incompatible-mode");
            return WINDOWING_MODE_UNDEFINED;
        }

        final boolean hasLaunchWindowingModeOption = options != null
                && options.getLaunchWindowingMode() != WINDOWING_MODE_UNDEFINED;
        if (hasLaunchWindowingModeOption) {
            // ActivityOptions comes first.
            appendLog("desktop-first-but-has-launch-windowing-mode-options");
            return options.getLaunchWindowingMode();
        }

        final boolean isFullscreenRelaunch = source != null && source.getTask() != null
                && source.getTask().getWindowingMode() == WINDOWING_MODE_FULLSCREEN
                && source.getTask() == task;
        if (isFullscreenRelaunch) {
            if (Flags.enableDesktopFirstExemptedSourceBugfix()) {
                final boolean isSourceExempt = mDesktopModeCompatPolicy
                        .isTopActivityExemptFromDesktopWindowing(source.mActivityComponent,
                                source.isNoDisplay(), !source.occludesParent(),
                                task.getNonFinishingActivityCount(), source.mUserId, source.info,
                                source.getActivityType());
                if (!isSourceExempt) {
                    // Fullscreen relaunch is not a target of desktop-first policy.
                    appendLog("desktop-first-but-fullscreen-relaunch");
                    return WINDOWING_MODE_FULLSCREEN;
                }

                ActivityRecord rootActivity = task.getRootActivity();
                if (rootActivity != null
                        && mDesktopModeCompatPolicy.isPartOfDefaultHomePackageOrNoHomeAvailable(
                                rootActivity.mActivityComponent.getPackageName(),
                                rootActivity.mUserId,
                                rootActivity.mActivityComponent.getClassName())) {
                    appendLog("desktop-first-but-fullscreen-relaunch-from-home");
                    return WINDOWING_MODE_FULLSCREEN;
                }

                // Fullscreen relaunch but the source activity was exempted from desktop, so we
                // continue to evaluate the desktop-first policy.
            } else {
                // Fullscreen relaunch is not a target of desktop-first policy.
                appendLog("desktop-first-but-fullscreen-relaunch");
                return WINDOWING_MODE_FULLSCREEN;
            }
        }

        if (DesktopExperienceFlags.ENABLE_DESKTOP_FIRST_TOP_FULLSCREEN_BUGFIX.isTrue()) {
            final Task launchRootCandidateFreeform = taskDisplayArea.getLaunchRootTask(
                    WINDOWING_MODE_FREEFORM, ACTIVITY_TYPE_STANDARD,
                    /* options= */ null, /* sourceTask= */ null, /* launchFlags= */ 0
            );

            if (Flags.enableDesktopFirstMultipleLaunchRootBugfix()) {
                final Task launchRootCandidateUndefined = taskDisplayArea.getLaunchRootTask(
                        WINDOWING_MODE_UNDEFINED, ACTIVITY_TYPE_STANDARD,
                        /* options= */ null, /* sourceTask= */ null, /* launchFlags= */ 0
                );
                if (launchRootCandidateFreeform != launchRootCandidateUndefined
                        && launchRootCandidateUndefined != null
                        && launchRootCandidateUndefined.mCreatedByOrganizer) {
                    // If a different launch root for WINDOWING_MODE_UNDEFINED is available, use it.
                    // This usually happens on CTS runs with TestTaskOrganizer.
                    Slog.w(TAG, "Multiple launch root detected. Skip entering desktop for " + task
                            + ", launchRootCandidateUndefined=" + launchRootCandidateUndefined
                            + ", launchRootCandidateFreeform=" + launchRootCandidateFreeform);
                    appendLog("desktop-first-but-undefined-launch-root-exists");
                    return WINDOWING_MODE_UNDEFINED;
                }
            }

            final boolean isAnyDeskActive = launchRootCandidateFreeform != null
                    && launchRootCandidateFreeform.mCreatedByOrganizer
                    && launchRootCandidateFreeform.getWindowingMode() == WINDOWING_MODE_FREEFORM;
            final boolean isHomeVisible = taskDisplayArea.getDisplayContent()
                    .getTask(t -> t.isActivityTypeHome() && t.isVisibleRequested()) != null;
            if (!isAnyDeskActive && !isHomeVisible) {
                appendLog("desktop-first-but-fullscreen-visible");
                return WINDOWING_MODE_FULLSCREEN;
            }
        }

        appendLog("forced-freeform-in-desktop-first");
        return WINDOWING_MODE_FREEFORM;
    }

    /**
     * Returns true is all possible source window modes are compatible with desktop mode.
     */
    private boolean checkSourceWindowModesCompatible(
            @Nullable Task task,
            @Nullable ActivityOptions options) {
        // 1. Check the task's own windowing mode.
        final boolean isTaskWindowModeCompatible = task == null
                || isCompatibleDesktopWindowingMode(task.getWindowingMode());
        // 2. Check the windowing mode from ActivityOptions, if they exist.
        // If options are null, we consider it compatible.
        final boolean isOptionsWindowModeCompatible = options == null
                || isCompatibleDesktopWindowingMode(options.getLaunchWindowingMode());
        // All checks must pass for the source window modes to be considered compatible.
        return isTaskWindowModeCompatible && isOptionsWindowModeCompatible;
    }

    /**
     * Returns true is the requesting window mode is one that can lead to the activity entering
     * desktop.
     */
    private boolean isCompatibleDesktopWindowingMode(
            @WindowConfiguration.WindowingMode int windowingMode) {
        return switch (windowingMode) {
            case WINDOWING_MODE_UNDEFINED,
                 WINDOWING_MODE_FULLSCREEN,
                 WINDOWING_MODE_FREEFORM -> true;
            default -> false;
        };
    }

    /**
     * Returns true if the given bounds are within the stables bounds of a given display.
     */
    private boolean areTaskBoundsValidForDisplay(@NonNull Rect taskBounds,
            @NonNull DisplayContent displayContent, boolean allowTopZero) {
        final Rect displayStableBounds = new Rect();
        displayContent.getStableRect(displayStableBounds);
        if (allowTopZero) {
            // In pinned Desktop Mode the status bar auto-hides for top=0 windows (maximized,
            // tiled L/R, or dragged to top edge), so top=0..stableBounds.bottom is valid while
            // fullscreen trampoline bounds (bottom > stableBounds.bottom) are still rejected.
            displayStableBounds.top = displayContent.getBounds().top;
        }
        return displayStableBounds.contains(taskBounds);
    }

    /**
     * Return the bounds of an existing closing instance the launching task should inherit..
     */
    private Rect getInheritedExistingTaskBounds(
            @Nullable ActivityRecord sourceTaskActivity,
            @Nullable ActivityRecord existingVisibleTaskActivity,
            @Nullable ActivityRecord launchingActivity,
            @NonNull Task launchingTask) {
        if (launchingActivity == null) return null;
        if (sourceTaskActivity != null && shouldInheritExistingTaskBounds(sourceTaskActivity,
                launchingActivity, launchingTask)) {
            return sourceTaskActivity.getBounds();
        }
        if (existingVisibleTaskActivity != null && shouldInheritExistingTaskBounds(
                existingVisibleTaskActivity, launchingActivity, launchingTask)) {
            return existingVisibleTaskActivity.getBounds();
        }
        return null;
    }

    /**
     * Whether the launching task should inherit the task bounds of the given activity.
     */
    private boolean shouldInheritExistingTaskBounds(
            @NonNull ActivityRecord activityToCheck,
            @NonNull ActivityRecord launchingActivity,
            @NonNull Task launchingTask) {
        if (Flags.enableTrampolineTaskAffinityBugfix()) {
            if (!Objects.equals(activityToCheck.getTask().getBasePackageName(),
                    launchingTask.getBasePackageName())) {
                // Tasks belong to different packages so do not inherit.
                return false;
            }
        } else {
            if (!Objects.equals(activityToCheck.packageName, launchingActivity.packageName)) {
                // Activities are not from the same package so do not inherit.
                return false;
            }
        }
        if (activityToCheck.mUserId != launchingTask.mUserId) {
            // Activities belong to different users so do not inherit.
            return false;
        }
        if (activityToCheck.getTask().mTaskId == launchingTask.mTaskId) {
            // Activities belong to the same task, no need to inherit.
            return false;
        }
        if (isLaunchingNewSingleTask(launchingActivity.launchMode)
                && isClosingExitingInstance(launchingTask.getBaseIntent().getFlags())) {
            // Single instance task where the existing activity is closing so safe to inherit as
            // there is no worry of content overlapping and being obscured.
            return true;
        }
        // Safe to inherit activity bounds if activity is no longer visible as there is no worry of
        // content overlapping and being obscured.
        return !activityToCheck.isVisible();
    }

    /**
     * Returns true if the bounds should be persisted from the source activity for
     * tab tearing trampoline launches.
     */
    private boolean persisitSourceBoundsForTabTearingTrampoline(
            @NonNull ActivityRecord source,
            @Nullable ActivityRecord activity) {
        return DesktopExperienceFlags.ENABLE_INTERACTION_DEPENDENT_TAB_TEARING_BOUNDS.isTrue()
                && activity != null
                && source.isNoDisplay()
                && source.packageName.equals(activity.packageName)
                && isChromiumDragAndDropAction(activity);
    }

    /**
     * Returns true if the given activity action is a chromium drag and drop.
     */
    private boolean isChromiumDragAndDropAction(@NonNull ActivityRecord activity) {
        return ACTION_DRAG_DROP_VIEW.equals(activity.intent.getAction());
    }

    /**
     * Returns true if the launch mode will result in a single new task being created for the
     * activity.
     */
    private boolean isLaunchingNewSingleTask(int launchMode) {
        return launchMode == LAUNCH_SINGLE_TASK
                || launchMode == LAUNCH_SINGLE_INSTANCE
                || launchMode == LAUNCH_SINGLE_INSTANCE_PER_TASK;
    }

    /**
     * Returns true if the intent will result in an existing task instance being closed if a new
     * one appears.
     */
    private boolean isClosingExitingInstance(int intentFlags) {
        return (intentFlags & FLAG_ACTIVITY_CLEAR_TASK) != 0
                || (intentFlags & FLAG_ACTIVITY_MULTIPLE_TASK) == 0;
    }
}
