package com.xlythe.camera.compose.desktop

import com.sun.jna.Callback
import com.sun.jna.CallbackReference
import com.sun.jna.Memory
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer

/**
 * An Objective-C block whose body is a JNA callback, for the macOS APIs that answer through a
 * completion block. JNA has no blocks of its own, so this lays one out as clang lays out a
 * global block: since a global block is never copied or freed, macOS can hold it and call it
 * later, for as long as this object is kept.
 */
internal class ObjcBlock(
    /** The block's body. Its first argument is the block itself; the block's own follow. */
    private val body: Callback,
) {
    /** The block's descriptor: a reserved word, then the size of the block. */
    private val descriptor = Memory(DESCRIPTOR_SIZE).apply {
        setLong(0, 0)
        setLong(8, LITERAL_SIZE)
    }

    /** The block, to pass where an API takes one: isa, flags, reserved, invoke, descriptor. */
    val pointer: Pointer = Memory(LITERAL_SIZE).apply {
        setPointer(0, globalBlockClass)
        setInt(8, BLOCK_IS_GLOBAL)
        setInt(12, 0)
        setPointer(16, CallbackReference.getFunctionPointer(body))
        setPointer(24, descriptor)
    }

    companion object {
        /** The size of a block without captured variables, on a 64-bit Mac. */
        private const val LITERAL_SIZE = 32L

        /** The size of a descriptor without copy, dispose or signature. */
        private const val DESCRIPTOR_SIZE = 16L

        /** BLOCK_IS_GLOBAL: copying the block returns it, and releasing it does nothing. */
        private const val BLOCK_IS_GLOBAL = 1 shl 28

        /** _NSConcreteGlobalBlock, the class of every global block. */
        private val globalBlockClass: Pointer by lazy {
            NativeLibrary.getInstance("System").getGlobalVariableAddress("_NSConcreteGlobalBlock")
        }
    }
}
