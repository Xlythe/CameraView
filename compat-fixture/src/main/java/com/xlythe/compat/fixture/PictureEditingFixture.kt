// A deprecated declaration is API until it is removed, so it is called here too.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.xlythe.compat.fixture

import android.content.Context
import android.net.Uri
import com.xlythe.compose.camera.editPicture
import com.xlythe.compose.camera.editVideoFrame
import com.xlythe.view.camera.edit.PictureEdits
import java.io.File

suspend fun editPictureEveryArgument() {
    read<File>(editPicture(
        context = stub<Context>(),
        source = stub<Uri>(),
        output = stub<File>(),
        edits = stub<PictureEdits>(),
        format = stub<Int>(),
        quality = stub<Int>(),
        maxOutputPixels = stub<Long>(),
        motionPhotoPolicy = stub<Int>(),
    ))
}

suspend fun editPictureRequiredArguments() {
    read<File>(editPicture(
        context = stub<Context>(),
        source = stub<Uri>(),
        output = stub<File>(),
        edits = stub<PictureEdits>(),
    ))
}

suspend fun editVideoFrameEveryArgument() {
    read<File>(editVideoFrame(
        context = stub<Context>(),
        video = stub<Uri>(),
        frameTimeMillis = stub<Long>(),
        output = stub<File>(),
        edits = stub<PictureEdits>(),
        format = stub<Int>(),
        quality = stub<Int>(),
        maxOutputPixels = stub<Long>(),
    ))
}

suspend fun editVideoFrameRequiredArguments() {
    read<File>(editVideoFrame(
        context = stub<Context>(),
        video = stub<Uri>(),
        frameTimeMillis = stub<Long>(),
        output = stub<File>(),
        edits = stub<PictureEdits>(),
    ))
}
