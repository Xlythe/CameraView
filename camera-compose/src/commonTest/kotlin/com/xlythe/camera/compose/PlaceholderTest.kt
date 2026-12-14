package com.xlythe.camera.compose

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.assertWidthIsEqualTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class PlaceholderTest : PlatformTest() {
    @Test
    fun composesAtTheSizeItIsGiven() = runComposeUiTest {
        setContent {
            Placeholder(Modifier.size(24.dp).testTag("placeholder"))
        }

        onNodeWithTag("placeholder")
                .assertWidthIsEqualTo(24.dp)
                .assertHeightIsEqualTo(24.dp)
    }
}
