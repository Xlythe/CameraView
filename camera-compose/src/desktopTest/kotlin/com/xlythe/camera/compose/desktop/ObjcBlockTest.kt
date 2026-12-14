package com.xlythe.camera.compose.desktop

import com.sun.jna.Callback
import com.sun.jna.Function
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.xlythe.camera.compose.media.DesktopOs
import com.xlythe.camera.compose.media.DesktopPlatform
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The block macOS's access request answers through, laid out by hand for JNA. The request
 * itself would show the person at the Mac a prompt, so the same block goes to an API that calls
 * a block at once: NSArray's enumerateObjectsUsingBlock.
 */
class ObjcBlockTest {
    /** enumerateObjectsUsingBlock's body: the block, then each object, its index and a stop flag. */
    private fun interface Enumerator : Callback {
        fun invoke(block: Pointer?, item: Pointer?, index: Long, stop: Pointer?)
    }

    /** The Objective-C runtime's functions the test calls. */
    private interface ObjC : Library {
        fun objc_getClass(name: String): Pointer?

        fun sel_registerName(name: String): Pointer
    }

    @Test
    fun macOsCallsABlockMadeInTheJvm() {
        if (DesktopPlatform.current()?.os != DesktopOs.MACOS) return
        val objc = Native.load("objc", ObjC::class.java)
        val msgSend = Function.getFunction("objc", "objc_msgSend")
        fun send(receiver: Pointer, selector: String, vararg arguments: Any): Pointer? =
            msgSend.invoke(
                Pointer::class.java, arrayOf(receiver, objc.sel_registerName(selector), *arguments),
            ) as Pointer?

        val strings = objc.objc_getClass("NSString")!!
        val words = listOf("front", "back", "external").map { word ->
            val bytes = word.toByteArray()
            val utf8 = Memory(bytes.size + 1L).apply {
                write(0, bytes, 0, bytes.size)
                setByte(bytes.size.toLong(), 0)
            }
            send(strings, "stringWithUTF8String:", utf8)!!
        }
        val items = Memory(Native.POINTER_SIZE * 3L).apply {
            words.forEachIndexed { i, word -> setPointer(i * Native.POINTER_SIZE.toLong(), word) }
        }
        val array = send(objc.objc_getClass("NSArray")!!, "arrayWithObjects:count:", items, 3L)!!

        val seen = mutableListOf<String>()
        val block = ObjcBlock(
            Enumerator { _, item, index, _ ->
                val text = send(item!!, "UTF8String")!!.getString(0, "UTF-8")
                seen += "$index:$text"
            },
        )
        send(array, "enumerateObjectsUsingBlock:", block.pointer)

        assertEquals(listOf("0:front", "1:back", "2:external"), seen)
    }
}
