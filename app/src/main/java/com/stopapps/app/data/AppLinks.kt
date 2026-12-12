package com.stopapps.app.data

/**
 * External links shown in the app's About section.
 *
 * TODO(user): replace the placeholder below with the real, publicly
 * reachable privacy policy URL before Play submission. Play requires the
 * same URL in the store listing and inside the app. Until it is replaced,
 * the in-app row explains that the link is not set yet instead of opening
 * a placeholder page.
 */
object AppLinks {
    const val PRIVACY_POLICY_URL: String =
        "https://example.com/REPLACE_WITH_PRIVACY_POLICY_URL"

    /** True once a real privacy policy URL has been configured. */
    val isPrivacyPolicyConfigured: Boolean
        get() = !PRIVACY_POLICY_URL.contains("REPLACE_WITH")
}
