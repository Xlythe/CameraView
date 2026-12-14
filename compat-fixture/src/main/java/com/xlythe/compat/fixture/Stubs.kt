package com.xlythe.compat.fixture

/**
 * Stands in for an argument of type [T]. The fixture is compiled, never run, so naming the type is
 * all an argument needs to do: it holds the parameter to the type callers pass.
 */
internal fun <T> stub(): T = throw UnsupportedOperationException("The fixture is never run")

/** Takes a result as the type a caller reads it as, so a change to a return type fails here. */
@Suppress("UNUSED_PARAMETER")
internal fun <T> read(value: T) {}
