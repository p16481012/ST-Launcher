package app.tavernbridge.launcher.share

import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.Base64

private fun ByteArray.begins(prefix: ByteArray): Boolean =
    size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }

private val asciiPrefix = "ASCII\u0000\u0000\u0000".toByteArray()
private val unicodePrefix = "UNICODE\u0000".toByteArray()
private val unspecifiedPrefix = ByteArray(8)
private fun strictText(bytes: ByteArray, start: Int, charset: Charset): String =
    charset.newDecoder().decode(ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()

internal fun parseCharacterComment(raw: ByteArray, order: ByteOrder): EmbeddedCardDocument? {
    val offset: Int
    val charset: Charset
    when {
        raw.begins(unicodePrefix) -> {
            offset = 8
            charset = when {
                raw.size > 9 && ((raw[8] == (-1).toByte() && raw[9] == (-2).toByte()) ||
                    (raw[8] == (-2).toByte() && raw[9] == (-1).toByte())) -> Charsets.UTF_16
                order == ByteOrder.LITTLE_ENDIAN -> Charsets.UTF_16LE
                else -> Charsets.UTF_16BE
            }
        }
        else -> {
            offset = if (raw.begins(asciiPrefix) || raw.begins(unspecifiedPrefix)) 8 else 0
            charset = Charsets.UTF_8
        }
    }
    val text = try { strictText(raw, offset, charset) } catch (_: CharacterCodingException) {
        if (raw.getOrNull(offset) == '{'.code.toByte()) invalidEmbeddedCard() else return null
    }
    val clean = text.trimEnd('\u0000').removePrefix("\uFEFF")
    val body = clean.trim()
    if (body.isEmpty()) return null
    val decoded = when {
        body.startsWith('{') -> clean
        body.startsWith("123,") -> {
            // Old WebP writers serialized a Uint8Array as comma-separated decimal UTF-8 bytes.
            val bytes = ByteArray(body.length / 2 + 1)
            var index = 0
            var n = 0
            while (index < body.length) {
                val start = index
                var value = 0
                while (index < body.length && body[index] in '0'..'9') {
                    value = value * 10 + (body[index++] - '0')
                    if (index - start > 3 || value > 255) invalidEmbeddedCard()
                }
                if (start == index) invalidEmbeddedCard()
                bytes[n++] = value.toByte()
                if (index < body.length && (body[index++] != ',' || index == body.length)) invalidEmbeddedCard()
            }
            try { strictText(bytes.copyOf(n), 0, Charsets.UTF_8) } catch (_: CharacterCodingException) { invalidEmbeddedCard() }
        }
        else -> {
            // lenML JPEG/WebP cards carry the same base64 JSON as the PNG card text field.
            // Do not interpret ordinary camera captions, or search arbitrary metadata for JSON.
            val encoded = body.filterNot { it == ' ' || it == '\r' || it == '\n' || it == '\t' }
            val bytes = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) {
                if (encoded.startsWith("eyJ")) invalidEmbeddedCard() else return null
            }
            val first = bytes.indexOfFirst { it != 32.toByte() && it != 9.toByte() && it != 10.toByte() && it != 13.toByte() }
            if (first < 0 || bytes[first] != '{'.code.toByte()) return null
            try { strictText(bytes, 0, Charsets.UTF_8) } catch (_: CharacterCodingException) { invalidEmbeddedCard() }
        }
    }
    return try {
        JsonReader(StringReader(decoded)).use { reader ->
            reader.strictness = Strictness.STRICT
            val root = CardIdentity()
            var data: CardIdentity? = null
            if (reader.peek() != JsonToken.BEGIN_OBJECT) invalidEmbeddedCard()
            reader.beginObject()
            val seen = mutableSetOf<String>()
            while (reader.hasNext()) {
                val key = reader.nextName()
                if (key in identityKeys || key == "data") {
                    if (!seen.add(key)) invalidEmbeddedCard()
                    if (key == "data") {
                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            data = CardIdentity()
                            reader.beginObject()
                            val inData = mutableSetOf<String>()
                            while (reader.hasNext()) {
                                val k = reader.nextName()
                                if (k in identityKeys && !inData.add(k)) invalidEmbeddedCard()
                                data.read(k, reader)
                            }
                            reader.endObject()
                        } else reader.skipValue()
                    } else root.read(key, reader)
                } else reader.skipValue()
            }
            reader.endObject()
            if (reader.peek() != JsonToken.END_DOCUMENT) invalidEmbeddedCard()
            val (keyword, identity) = when (root.spec) {
                "chara_card_v3" -> "ccv3" to (data ?: invalidEmbeddedCard())
                "chara_card_v2" -> "chara" to (data ?: invalidEmbeddedCard())
                null -> {
                    // Unversioned Tavern V1 has descriptive AND dialogue/persona fields;
                    // a photographer's {"name":"…"} is not a character card.
                    if (!root.description || !root.roleplay) return null
                    "chara" to root
                }
                else -> if (root.spec!!.startsWith("chara_card_")) invalidEmbeddedCard() else return null
            }
            val name = cardText(identity.name)
            if (name.isBlank()) invalidEmbeddedCard()
            EmbeddedCardDocument(keyword, decoded.toByteArray(Charsets.UTF_8), name, cardText(identity.creator))
        }
    } catch (_: IOException) { invalidEmbeddedCard() }
}

private val identityKeys = setOf("name", "creator", "spec", "description", "personality", "scenario", "first_mes", "mes_example")
private class CardIdentity {
    var name = ""
    var creator = ""
    var spec: String? = null
    var description = false
    var roleplay = false
    fun read(key: String, reader: JsonReader) {
        if (key !in identityKeys || reader.peek() != JsonToken.STRING) {
            reader.skipValue()
        } else when (key) {
            "name" -> name = reader.nextString()
            "creator" -> creator = reader.nextString()
            "spec" -> spec = reader.nextString()
            "description" -> { description = true; reader.skipValue() }
            else -> { roleplay = true; reader.skipValue() }
        }
    }
}
