package com.xlythe.camera.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/**
 * Robolectric, which gives Compose an Android to compose into on the JVM. At API 34: Compose's
 * test idling calls InputManager.getInstance(), which was removed from the platform afterwards
 * and which Robolectric doesn't stand in for, so a newer level fails before any test runs.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
actual abstract class PlatformTest actual constructor()
