package com.xlythe.camera.compose

import kotlinx.coroutines.runBlocking

/**
 * [ExtrasContract] on the desktop's codecs. The desktop has no reader of gain maps or motion
 * photos of its own, so [PictureExtras] finds them and Skia decodes the gain map; Android's own
 * decoder reads these exports too, in the pull request's proof.
 */
class DesktopExtrasContractTest : ExtrasContract() {
    override fun withExtras(test: suspend ExtrasScene.() -> Unit) {
        val scene = TestExtrasScene(
            TestEditScene(::DesktopPictures) { println("$it (${System.getProperty("os.name")})") },
            readsGainMaps = true,
            heifKeepsGainMap = false,
            exactClips = true,
            gainMaps = { path ->
                PictureExtras.read(read(path)).gainMap?.let { gainMap ->
                    pixels(platform.decode(write("read-gain-map.jpg", gainMap.jpeg), MimeType.JPEG, null))
                }
            },
            clips = { path -> PictureExtras.read(read(path)).clip?.mp4 },
        )
        try {
            runBlocking { scene.test() }
        } finally {
            scene.close()
        }
    }
}
