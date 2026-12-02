/*
 * Copyright (C) 2017 The Android Open Source Project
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

package com.android.systemui.shared.recents;

// NOTE: the numbers here are (transaction code read from the ROM's SystemUI) - 1, because the generated code adds FIRST_CALL_TRANSACTION (1).

import android.graphics.Rect;
import android.graphics.Region;
import android.os.Bundle;

/**
 * Android 12L (LineageOS 19.1) version of the interface SystemUI calls on the launcher. Numbers read from the ROM's SystemUI.apk
 * (SQ3A.220705.004). All oneway.
 */
oneway interface IOverviewProxy {
    void onOverviewToggle() = 6;
    void onOverviewShown(boolean triggeredFromAltTab) = 7;
    void onOverviewHidden(boolean triggeredFromAltTab, boolean triggeredFromHomeKey) = 8;
    void onActiveNavBarRegionChanges(in Region activeRegion) = 11;
    void onInitialize(in Bundle params) = 12;
    void onAssistantAvailable(boolean available) = 13;
    void onBackAction(boolean completed, int downX, int downY, boolean isButton, boolean gestureSwipeLeft) = 15;
    void onSystemUiStateChanged(int stateFlags) = 16;
    void onSplitScreenSecondaryBoundsChanged(in Rect bounds, in Rect insets) = 17;
    void onRotationProposal(int rotation, boolean isValid) = 18;
    void disable(int displayId, int state1, int state2, boolean animate) = 19;
    void onSystemBarAttributesChanged(int displayId, int behavior) = 20;
    void onScreenTurnedOn() = 21;
    void onNavButtonsDarkIntensityChanged(float darkIntensity) = 22;
}
