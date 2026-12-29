/*
 * Copyright (C) 2026 CostumofXun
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

package com.android.wm.shell.desktopmode;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Lightweight in-process bridge notifying SystemUI's status bar window when a desktop window is
 * maximized/overlapping the top bar or in true fullscreen/immersive mode.
 */
public final class DesktopStatusBarVisibilityState {
    /** Listener invoked whenever the auto-hide request changes for a display. */
    public interface Listener {
        /** Called with the target display id and whether the status bar should auto-hide. */
        void onStatusBarAutoHideChanged(int displayId, boolean shouldHide);
    }

    private static final ConcurrentHashMap<Integer, Boolean> sHiddenByDisplay =
            new ConcurrentHashMap<>();
    private static final CopyOnWriteArrayList<Listener> sListeners = new CopyOnWriteArrayList<>();

    private DesktopStatusBarVisibilityState() {}

    /** Updates the auto-hide state for {@code displayId} (deduplicated). */
    public static void update(int displayId, boolean shouldHide) {
        final Boolean prev = sHiddenByDisplay.put(displayId, shouldHide);
        if (Objects.equals(prev, shouldHide)) {
            return;
        }
        for (Listener listener : sListeners) {
            listener.onStatusBarAutoHideChanged(displayId, shouldHide);
        }
    }

    /** Registers a listener and replays current state for all known displays. */
    public static void addListener(Listener listener) {
        sListeners.addIfAbsent(listener);
        for (Map.Entry<Integer, Boolean> entry : sHiddenByDisplay.entrySet()) {
            listener.onStatusBarAutoHideChanged(entry.getKey(), Boolean.TRUE.equals(entry.getValue()));
        }
    }

    /** Unregisters a previously added listener. */
    public static void removeListener(Listener listener) {
        sListeners.remove(listener);
    }
}
