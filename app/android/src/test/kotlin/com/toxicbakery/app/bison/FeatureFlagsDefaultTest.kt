package com.toxicbakery.app.bison

import com.toxicbakery.app.bison.model.FeatureFlags
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Checks the default feature flags in a build with no Gradle flag overrides, as in CI.
 *
 * FIDO2 security keys stay off by default (issue #23). The Mosh UDP backbone is on by default (issue #22).
 */
class FeatureFlagsDefaultTest {

    @Test
    fun hardwareSecurityKeysAreOffByDefault() {
        assertFalse(BuildConfig.HARDWARE_SECURITY_KEYS)
        assertFalse(FeatureFlags().hardwareSecurityKeys)
    }

    @Test
    fun moshTransportIsOnByDefault() {
        assertTrue(BuildConfig.MOSH_TRANSPORT)
        assertTrue(FeatureFlags().moshTransport)
    }
}
