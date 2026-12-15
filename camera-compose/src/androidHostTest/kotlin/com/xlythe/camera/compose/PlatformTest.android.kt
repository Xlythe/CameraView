package com.xlythe.camera.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Robolectric, which gives Compose an Android to compose into on the JVM. At API 34: Compose's
 * test idling calls InputManager.getInstance(), which was removed from the platform afterwards
 * and which Robolectric doesn't stand in for, so a newer level fails before any test runs. With
 * Android's own graphics, so a picture the tests draw has pixels to read back.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
actual abstract class PlatformTest actual constructor()
