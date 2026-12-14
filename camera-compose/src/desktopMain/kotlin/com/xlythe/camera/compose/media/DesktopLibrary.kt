package com.xlythe.camera.compose.media

import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import com.xlythe.camera.compose.FolderLibrary
import com.xlythe.camera.compose.MimeType
import okio.FileSystem
import okio.Path
import okio.Path.Companion.toPath
import okio.SYSTEM
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The desktop's shared library: the user's own Pictures folder for pictures and Videos folder
 * (Movies on macOS) for videos, where the OS's own camera apps and file managers look. Items are
 * named from the local time they're added, as camera apps name them, with a number after a name
 * that's taken.
 */
internal object DesktopLibrary {
    /** The library for [os], with its folders found for the user running the process. */
    fun create(os: DesktopOs, fileSystem: FileSystem = FileSystem.SYSTEM): FolderLibrary {
        val folders = DesktopFolders.of(os)
        return FolderLibrary(
            fileSystem,
            folderFor = { if (it.isVideo) folders.videos else folders.pictures },
            nameFor = { name(it, LocalDateTime.now()) },
        )
    }

    /** What an item of [mimeType] added at [time] is called, without its extension. */
    fun name(mimeType: MimeType, time: LocalDateTime): String =
        (if (mimeType.isVideo) "VID_" else "IMG_") + NAME_TIME.format(time)

    /** Whether media of this type is a video. */
    private val MimeType.isVideo: Boolean
        get() = value.startsWith("video/")

    /** The time in a name, sortable as text. */
    private val NAME_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)
}

/** A user's pictures and videos folders. */
internal data class DesktopFolders(
    /** Where pictures go. */
    val pictures: Path,
    /** Where videos go. */
    val videos: Path,
) {
    companion object {
        /** The folders of the user running the process, on [os]. */
        fun of(os: DesktopOs): DesktopFolders {
            val home = System.getProperty("user.home")
            return when (os) {
                DesktopOs.MACOS -> DesktopFolders(
                    File(home, "Pictures").path.toPath(), File(home, "Movies").path.toPath())
                DesktopOs.WINDOWS -> DesktopFolders(
                    (KnownFolders.path(KnownFolders.PICTURES) ?: File(home, "Pictures").path).toPath(),
                    (KnownFolders.path(KnownFolders.VIDEOS) ?: File(home, "Videos").path).toPath(),
                )
                DesktopOs.LINUX -> {
                    val config = System.getenv("XDG_CONFIG_HOME")?.takeIf { it.isNotEmpty() }
                        ?: File(home, ".config").path
                    val dirs = File(config, "user-dirs.dirs").takeIf { it.isFile }?.readText()
                    DesktopFolders(
                        xdgUserDir(dirs, "XDG_PICTURES_DIR", home) ?: File(home, "Pictures").path.toPath(),
                        xdgUserDir(dirs, "XDG_VIDEOS_DIR", home) ?: File(home, "Videos").path.toPath(),
                    )
                }
            }
        }

        /**
         * The folder [key] names in the text of `user-dirs.dirs`, which xdg-user-dirs writes as
         * `KEY="$HOME/Folder"` or an absolute path, or null where it names none or only the home
         * folder, which the spec says means the folder is turned off.
         */
        fun xdgUserDir(dirs: String?, key: String, home: String): Path? {
            val line = dirs?.lineSequence()?.map(String::trim)?.firstOrNull { it.startsWith("$key=") }
                ?: return null
            val value = line.substringAfter('=').trim().removeSurrounding("\"")
            val path = when {
                value.startsWith("\$HOME/") -> File(home, value.removePrefix("\$HOME/")).path
                value.startsWith("/") -> value
                else -> return null
            }
            return path.takeIf { File(it).absolutePath != File(home).absolutePath }?.toPath()
        }
    }
}

/** Windows' known folders, which a user or an administrator may have moved from their defaults. */
private object KnownFolders {
    /** FOLDERID_Pictures. */
    const val PICTURES = "33E28130-4E1E-4676-835A-98395C3BC3BB"

    /** FOLDERID_Videos. */
    const val VIDEOS = "18989B1D-99B5-455B-841C-AB7C74E4DDFC"

    /** The folder [id] names for this user, or null where Windows doesn't say. */
    fun path(id: String): String? = runCatching {
        val shell32 = Native.load("shell32", Shell32Library::class.java)
        val ole32 = Native.load("ole32", Ole32Library::class.java)
        val result = PointerByReference()
        val status = shell32.SHGetKnownFolderPath(guid(id), 0, null, result)
        val path = result.value ?: return@runCatching null
        try {
            if (status == 0) path.getWideString(0) else null
        } finally {
            ole32.CoTaskMemFree(path)
        }
    }.getOrNull()

    /** A GUID in its in-memory layout: a 32-bit, two 16-bit little-endian fields, and 8 bytes. */
    private fun guid(id: String): Memory {
        val hex = id.replace("-", "")
        val memory = Memory(16)
        memory.setInt(0, hex.substring(0, 8).toLong(16).toInt())
        memory.setShort(4, hex.substring(8, 12).toInt(16).toShort())
        memory.setShort(6, hex.substring(12, 16).toInt(16).toShort())
        for (i in 0 until 8) {
            memory.setByte(8L + i, hex.substring(16 + i * 2, 18 + i * 2).toInt(16).toByte())
        }
        return memory
    }
}

/** shell32, for known folders. */
private interface Shell32Library : Library {
    fun SHGetKnownFolderPath(id: Pointer, flags: Int, token: Pointer?, path: PointerByReference): Int
}

/** ole32, which frees what shell32 allocates. */
private interface Ole32Library : Library {
    fun CoTaskMemFree(memory: Pointer)
}
