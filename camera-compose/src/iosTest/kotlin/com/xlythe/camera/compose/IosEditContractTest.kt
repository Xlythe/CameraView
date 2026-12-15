package com.xlythe.camera.compose

import kotlinx.coroutines.runBlocking

/** [EditContract] on ImageIO's codecs, in the simulator. */
class IosEditContractTest : EditContract() {
    override fun withPictures(test: suspend EditScene.() -> Unit) {
        val scene = TestEditScene({ IosPictures(it) }) { println("$it (iOS)") }
        try {
            runBlocking { scene.test() }
        } finally {
            scene.close()
        }
    }
}
