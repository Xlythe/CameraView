package com.xlythe.camera.compose

import kotlinx.coroutines.runBlocking

/** [EditContract] on the desktop's codecs, through Skia, on whichever OS runs the tests. */
class DesktopEditContractTest : EditContract() {
    override fun withPictures(test: suspend EditScene.() -> Unit) {
        val scene = TestEditScene(::DesktopPictures) { println("$it (${System.getProperty("os.name")})") }
        try {
            runBlocking { scene.test() }
        } finally {
            scene.close()
        }
    }
}
