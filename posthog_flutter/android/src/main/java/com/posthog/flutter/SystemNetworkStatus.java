package com.posthog.flutter;

import android.content.Context;
import com.posthog.android.internal.PostHogAndroidNetworkStatus;
import com.posthog.internal.PostHogNetworkStatus;

/**
 * Creates the network status the Android SDK uses by default. In Java because the class is internal
 * for Kotlin. posthog-android is pinned to an exact version, so the constructor cannot change unnoticed.
 */
final class SystemNetworkStatus {
    private SystemNetworkStatus() {}

    static PostHogNetworkStatus create(Context context) {
        return new PostHogAndroidNetworkStatus(context);
    }
}
