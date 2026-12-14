package com.xlythe.camera.compose.desktop

/**
 * One structure of a GStreamer caps string, such as `video/x-raw, format=(string)NV12,
 * width=(int)1280`: its media type, its caps features, and its fields.
 */
internal data class CapsStructure(
    /** The media type, such as `video/x-raw` or `image/jpeg`. */
    val name: String,
    /**
     * The caps features in brackets after the name, such as `memory:GLMemory`, or null for
     * buffers in system memory, which is what the JVM can read.
     */
    val features: String?,
    /** The fields by name, in the order they're written. */
    val fields: Map<String, CapsValue>,
)

/** A field's value in a caps string. */
internal sealed interface CapsValue {
    /** One value, as written, such as `1280`, `30/1` or `NV12`, with its type where given. */
    data class Scalar(
        /** The type in brackets before it, such as `int`, or null where none is written. */
        val type: String?,
        /** The value, unquoted and unescaped. */
        val text: String,
    ) : CapsValue

    /** A choice of values: `{ a, b }`. */
    data class Choice(
        /** The values, any of which the structure takes. */
        val values: List<CapsValue>,
    ) : CapsValue

    /** Every value from [min] to [max]: `[ min, max ]`, or `[ min, max, step ]`. */
    data class Span(
        /** The lowest value. */
        val min: CapsValue,
        /** The highest value. */
        val max: CapsValue,
        /** The step between values, where one is given. */
        val step: CapsValue?,
    ) : CapsValue

    /** An ordered array: `< a, b >`. */
    data class Sequence(
        /** The values, in order. */
        val values: List<CapsValue>,
    ) : CapsValue
}

/**
 * Parses the caps strings GStreamer writes with gst_caps_to_string, as a device reports what it
 * streams. `ANY`, `EMPTY` and `NONE` hold no structures. Throws [IllegalArgumentException] on a
 * string GStreamer wouldn't write.
 */
internal object CapsParser {
    /** The structures of [caps], in order. */
    fun parse(caps: String): List<CapsStructure> {
        val trimmed = caps.trim()
        if (trimmed.isEmpty() || trimmed == "ANY" || trimmed == "EMPTY" || trimmed == "NONE") {
            return emptyList()
        }
        val reader = Reader(trimmed)
        val structures = mutableListOf<CapsStructure>()
        while (true) {
            structures += reader.structure()
            reader.skipSpaces()
            if (reader.atEnd()) return structures
            reader.expect(';')
        }
    }

    /** Reads a caps string from its start, one piece at a time. */
    private class Reader(
        /** The caps string. */
        private val text: String,
    ) {
        /** Where the next piece starts. */
        private var position = 0

        fun atEnd(): Boolean = position >= text.length

        fun skipSpaces() {
            while (!atEnd() && text[position].isWhitespace()) position++
        }

        fun expect(char: Char) {
            skipSpaces()
            require(!atEnd() && text[position] == char) {
                "Expected '$char' at $position of \"$text\""
            }
            position++
        }

        /** Whether [char] is next, which is then consumed. */
        fun take(char: Char): Boolean {
            skipSpaces()
            if (!atEnd() && text[position] == char) {
                position++
                return true
            }
            return false
        }

        fun structure(): CapsStructure {
            skipSpaces()
            val name = token(stopAt = ",;(")
            require(name.isNotEmpty()) { "A structure has a name at $position of \"$text\"" }
            var features: String? = null
            if (take('(')) {
                val end = text.indexOf(')', position)
                require(end >= 0) { "Unclosed caps features in \"$text\"" }
                features = text.substring(position, end).trim()
                position = end + 1
            }
            val fields = linkedMapOf<String, CapsValue>()
            while (take(',')) {
                skipSpaces()
                val key = token(stopAt = "=")
                expect('=')
                fields[key] = value()
            }
            return CapsStructure(name, features, fields)
        }

        fun value(): CapsValue {
            skipSpaces()
            var type: String? = null
            if (take('(')) {
                val end = text.indexOf(')', position)
                require(end >= 0) { "Unclosed type in \"$text\"" }
                type = text.substring(position, end).trim()
                position = end + 1
                skipSpaces()
            }
            require(!atEnd()) { "A value is missing at the end of \"$text\"" }
            return when (text[position]) {
                '{' -> {
                    position++
                    CapsValue.Choice(items('}', type))
                }
                '<' -> {
                    position++
                    CapsValue.Sequence(items('>', type))
                }
                '[' -> {
                    position++
                    val items = items(']', type)
                    require(items.size == 2 || items.size == 3) { "A range has two or three values" }
                    CapsValue.Span(items[0], items[1], items.getOrNull(2))
                }
                '"' -> CapsValue.Scalar(type, quoted())
                else -> CapsValue.Scalar(type, token(stopAt = ",;]}>").trim())
            }
        }

        /** Values up to [close], each of [type] unless it names its own. */
        private fun items(close: Char, type: String?): List<CapsValue> {
            val values = mutableListOf<CapsValue>()
            if (take(close)) return values
            while (true) {
                val value = value()
                values += if (value is CapsValue.Scalar && value.type == null) {
                    value.copy(type = type)
                } else {
                    value
                }
                if (take(close)) return values
                expect(',')
            }
        }

        /** A bare word, up to any of [stopAt] or the end. */
        private fun token(stopAt: String): String {
            val start = position
            while (!atEnd() && text[position] !in stopAt) position++
            return text.substring(start, position).trim()
        }

        /**
         * A string in double quotes, as gst_value_serialize writes one: a backslash escapes the
         * next character, and three octal digits after one are a byte, as UTF-8 is written.
         */
        private fun quoted(): String {
            position++
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                require(!atEnd()) { "Unclosed string in \"$text\"" }
                val char = text[position++]
                when {
                    char == '"' -> return bytes.toString(Charsets.UTF_8.name())
                    char == '\\' -> {
                        require(!atEnd()) { "A string ends in an escape in \"$text\"" }
                        val octal = text.substring(position, minOf(position + 3, text.length))
                        if (octal.length == 3 && octal.all { it in '0'..'7' }) {
                            bytes.write(octal.toInt(8))
                            position += 3
                        } else {
                            bytes.write(text[position++].toString().toByteArray(Charsets.UTF_8))
                        }
                    }
                    else -> bytes.write(char.toString().toByteArray(Charsets.UTF_8))
                }
            }
        }
    }
}
