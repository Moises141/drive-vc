package com.example.drive_vc.transport

import com.example.drive_vc.model.Member

/**
 * Minimal pure-Kotlin JSON encoder/decoder for transport control payloads.
 * Produces standard JSON wire-compatible with org.json while working in
 * plain JVM unit tests where Android's org.json classes are stubbed.
 */
internal object ControlJson {

    fun encodeObject(fields: Map<String, Any?>): String {
        val sb = StringBuilder()
        sb.append('{')
        var first = true
        for ((key, value) in fields) {
            if (!first) sb.append(',')
            first = false
            appendQuoted(sb, key)
            sb.append(':')
            when (value) {
                null -> sb.append("null")
                is Boolean, is Int, is Long -> sb.append(value.toString())
                else -> appendQuoted(sb, value.toString())
            }
        }
        sb.append('}')
        return sb.toString()
    }

    fun encodeMemberList(members: List<Member>): String {
        val sb = StringBuilder()
        sb.append('[')
        members.forEachIndexed { index, m ->
            if (index > 0) sb.append(',')
            sb.append(
                encodeObject(
                    linkedMapOf(
                        "id" to m.id,
                        "alias" to m.alias,
                        "address" to m.bluetoothAddress,
                        "isHost" to m.isHost,
                        "isMuted" to m.isMuted,
                        "isSpeaking" to m.isSpeaking
                    )
                )
            )
        }
        sb.append(']')
        return sb.toString()
    }

    fun parseObject(json: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        val parser = Parser(json)
        parser.skipWhitespace()
        if (!parser.consumeIf('{')) return result
        parser.skipWhitespace()
        if (parser.consumeIf('}')) return result

        while (!parser.isAtEnd()) {
            parser.skipWhitespace()
            val key = parser.readString() ?: break
            parser.skipWhitespace()
            if (!parser.consumeIf(':')) break
            parser.skipWhitespace()
            val value = parser.readValueAsString() ?: ""
            result[key] = value
            parser.skipWhitespace()
            if (parser.consumeIf('}')) break
            if (!parser.consumeIf(',')) break
        }
        return result
    }

    fun parseMemberList(json: String): List<Member> {
        val members = mutableListOf<Member>()
        val parser = Parser(json)
        parser.skipWhitespace()
        if (!parser.consumeIf('[')) return members
        parser.skipWhitespace()
        if (parser.consumeIf(']')) return members

        while (!parser.isAtEnd()) {
            parser.skipWhitespace()
            val objText = parser.readRawObject() ?: break
            val map = parseObject(objText)
            val id = map["id"]
            val alias = map["alias"]
            if (id != null && alias != null) {
                members.add(
                    Member(
                        id = id,
                        alias = alias,
                        bluetoothAddress = map["address"] ?: "",
                        isHost = map["isHost"].toBoolean(),
                        isMuted = map["isMuted"].toBoolean(),
                        isSpeaking = map["isSpeaking"].toBoolean()
                    )
                )
            }
            parser.skipWhitespace()
            if (parser.consumeIf(']')) break
            if (!parser.consumeIf(',')) break
        }
        return members
    }

    private fun appendQuoted(sb: StringBuilder, value: String) {
        sb.append('"')
        for (ch in value) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun isAtEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun consumeIf(expected: Char): Boolean {
            if (pos < src.length && src[pos] == expected) {
                pos++
                return true
            }
            return false
        }

        fun readString(): String? {
            if (!consumeIf('"')) return null
            val sb = StringBuilder()
            while (pos < src.length) {
                val ch = src[pos++]
                when (ch) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= src.length) return null
                        when (val esc = src[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) return null
                                val hex = src.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: return null
                                sb.append(code.toChar())
                                pos += 4
                            }
                            else -> sb.append(esc)
                        }
                    }
                    else -> sb.append(ch)
                }
            }
            return null
        }

        fun readValueAsString(): String? {
            if (pos >= src.length) return null
            return if (src[pos] == '"') {
                readString()
            } else {
                val start = pos
                while (pos < src.length && src[pos] != ',' && src[pos] != '}' && src[pos] != ']' && !src[pos].isWhitespace()) {
                    pos++
                }
                val token = src.substring(start, pos)
                if (token == "null") "" else token
            }
        }

        fun readRawObject(): String? {
            if (pos >= src.length || src[pos] != '{') return null
            val start = pos
            var depth = 0
            var inString = false
            var escaped = false
            while (pos < src.length) {
                val ch = src[pos++]
                if (inString) {
                    if (escaped) {
                        escaped = false
                    } else if (ch == '\\') {
                        escaped = true
                    } else if (ch == '"') {
                        inString = false
                    }
                } else {
                    when (ch) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                return src.substring(start, pos)
                            }
                        }
                    }
                }
            }
            return null
        }
    }
}
