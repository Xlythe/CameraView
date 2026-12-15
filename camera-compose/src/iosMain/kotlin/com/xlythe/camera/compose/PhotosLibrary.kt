@file:OptIn(ExperimentalForeignApi::class)

package com.xlythe.camera.compose

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.Foundation.NSURL
import platform.Photos.PHAccessLevelAddOnly
import platform.Photos.PHAsset
import platform.Photos.PHAssetCreationRequest
import platform.Photos.PHAssetResource
import platform.Photos.PHAssetResourceManager
import platform.Photos.PHAssetResourceRequestOptions
import platform.Photos.PHAssetResourceTypePhoto
import platform.Photos.PHAssetResourceTypeVideo
import platform.Photos.PHAuthorizationStatus
import platform.Photos.PHAuthorizationStatusAuthorized
import platform.Photos.PHAuthorizationStatusDenied
import platform.Photos.PHAuthorizationStatusLimited
import platform.Photos.PHAuthorizationStatusRestricted
import platform.Photos.PHPhotoLibrary
import platform.Photos.PHPhotosErrorAccessRestricted
import platform.Photos.PHPhotosErrorAccessUserDenied
import platform.Photos.PHPhotosErrorIdentifierNotFound
import platform.Photos.PHPhotosErrorNotEnoughSpace
import kotlin.coroutines.resume

/** What the app may do with Photos, as the system says now. */
internal enum class LibraryAccess {
    /** It may add to Photos. */
    AUTHORIZED,

    /** It may add to Photos, and see only what the user picked. */
    LIMITED,

    /** The user said no. */
    DENIED,

    /** The device's owner, such as a parent or an employer, doesn't allow it. */
    RESTRICTED,

    /** Nobody has been asked yet. */
    NOT_DETERMINED,
}

/**
 * Photos, in plain values and calls: [PhKitPhotoLibrary] is PhotoKit, and the tests stand a
 * fake in its place.
 */
internal interface PhotoLibrarySystem {
    /** What the app may do to add to Photos now, read without asking the user anything. */
    fun addOnlyAccess(): LibraryAccess

    /**
     * Adds a copy of the file at [path] to Photos, as a video where [video] says, else a picture,
     * and calls [done] once, from any thread, with the new item's local identifier, or with null
     * and the error code where Photos refused.
     */
    fun add(path: String, video: Boolean, done: (identifier: String?, errorCode: Long?) -> Unit)

    /**
     * Hands the bytes of the item [identifier] to [chunk] in order, from any thread, then calls
     * [done] once, with an error code where reading failed: [NOT_FOUND] where there's no such
     * item the app can see.
     */
    fun read(identifier: String, chunk: (ByteArray) -> Unit, done: (errorCode: Long?) -> Unit)

    companion object {
        /** The error code for an item that isn't there, or that the app can't see. */
        const val NOT_FOUND = -1L
    }
}

/**
 * Photos as a [MediaLibrary]: pictures and videos are added through PhotoKit, which needs only
 * add-only access. The library never asks for access itself; where the app hasn't been given it,
 * adding fails with [MediaFailure.AccessDenied] and [access] says why, so the app asks when it
 * chooses. Reading back needs full access, which add-only access doesn't give.
 *
 * Once Photos has begun adding an item, it finishes: cancelling then leaves the item in Photos.
 */
internal class PhotosLibrary(
    /** Photos itself, or a fake. */
    private val system: PhotoLibrarySystem = PhKitPhotoLibrary,
) : MediaLibrary {
    /** What the app may do to add to Photos now. */
    val access: LibraryAccess
        get() = system.addOnlyAccess()

    override suspend fun add(path: String, mimeType: MimeType): LibraryReference {
        // Photos would ask the user itself where nobody has been asked, so it's never reached
        // then.
        when (system.addOnlyAccess()) {
            LibraryAccess.AUTHORIZED, LibraryAccess.LIMITED -> Unit
            else -> throw MediaException(MediaFailure.AccessDenied)
        }
        val (identifier, code) = suspendCancellableCoroutine { continuation ->
            system.add(path, mimeType.value.startsWith("video/")) { identifier, code ->
                if (continuation.isActive) continuation.resume(identifier to code)
            }
        }
        if (identifier == null) throw MediaException(failureOf(code))
        return LibraryReference(identifier)
    }

    override suspend fun read(reference: LibraryReference, consume: suspend (ByteArray) -> Unit) {
        val chunks = Channel<Result<ByteArray?>>(Channel.UNLIMITED)
        system.read(
            reference.value,
            chunk = { chunks.trySend(Result.success(it)) },
            done = { code ->
                chunks.trySend(
                    if (code == null) Result.success(null)
                    else Result.failure(MediaException(failureOf(code))))
            },
        )
        while (true) {
            val chunk = chunks.receive().getOrThrow() ?: break
            consume(chunk)
        }
    }

    /** What a PhotoKit error code says went wrong. */
    private fun failureOf(code: Long?): MediaFailure = when (code) {
        PhotoLibrarySystem.NOT_FOUND, PHPhotosErrorIdentifierNotFound -> MediaFailure.NotFound
        PHPhotosErrorAccessUserDenied, PHPhotosErrorAccessRestricted -> MediaFailure.AccessDenied
        PHPhotosErrorNotEnoughSpace -> MediaFailure.StorageFull
        else -> MediaFailure.IoError
    }
}

/** PhotoKit itself. */
internal object PhKitPhotoLibrary : PhotoLibrarySystem {
    override fun addOnlyAccess(): LibraryAccess = accessOf(
        // Add-only access arrived in iOS 14; before it, adding needed the one access there was.
        if (atLeastIos(14)) PHPhotoLibrary.authorizationStatusForAccessLevel(PHAccessLevelAddOnly)
        else PHPhotoLibrary.authorizationStatus())

    override fun add(path: String, video: Boolean, done: (String?, Long?) -> Unit) {
        var identifier: String? = null
        PHPhotoLibrary.sharedPhotoLibrary().performChanges({
            val request = PHAssetCreationRequest.creationRequestForAsset()
            request.addResourceWithType(
                if (video) PHAssetResourceTypeVideo else PHAssetResourceTypePhoto,
                NSURL.fileURLWithPath(path), null)
            identifier = request.placeholderForCreatedAsset?.localIdentifier
        }) { success, error ->
            if (success && identifier != null) done(identifier, null)
            else done(null, error?.code ?: PhotoLibrarySystem.NOT_FOUND)
        }
    }

    override fun read(identifier: String, chunk: (ByteArray) -> Unit, done: (Long?) -> Unit) {
        val asset = PHAsset.fetchAssetsWithLocalIdentifiers(listOf(identifier), null)
            .firstObject as? PHAsset
        val resource = asset?.let { PHAssetResource.assetResourcesForAsset(it) }
            ?.filterIsInstance<PHAssetResource>()
            ?.firstOrNull { it.type == PHAssetResourceTypePhoto || it.type == PHAssetResourceTypeVideo }
        if (resource == null) {
            done(PhotoLibrarySystem.NOT_FOUND)
            return
        }
        val options = PHAssetResourceRequestOptions().apply { networkAccessAllowed = true }
        PHAssetResourceManager.defaultManager().requestDataForAssetResource(
            resource, options, { data -> data?.let { chunk(it.toByteArray()) } },
        ) { error -> done(error?.code) }
    }

    /** What PhotoKit's [status] lets the app do. */
    private fun accessOf(status: PHAuthorizationStatus): LibraryAccess = when (status) {
        PHAuthorizationStatusAuthorized -> LibraryAccess.AUTHORIZED
        PHAuthorizationStatusLimited -> LibraryAccess.LIMITED
        PHAuthorizationStatusDenied -> LibraryAccess.DENIED
        PHAuthorizationStatusRestricted -> LibraryAccess.RESTRICTED
        else -> LibraryAccess.NOT_DETERMINED
    }
}
