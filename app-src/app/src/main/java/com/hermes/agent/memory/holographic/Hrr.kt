package com.hermes.agent.memory.holographic

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * HRR (Holographic Reduced Representations) — phase roop.
 *
 * Asal roop: `plugins/memory/holographic/holographic.py` — har
 * concept angles ka vector hai [0, 2π) me: bind = circular
 * convolution (phase jod), unbind = circular correlation (phase
 * ghataav), bundle = superposition (circular mean). Atoms
 * SHA-256 se bante hain, isliye representations har process /
 * machine par ek jaise hain.
 *
 * Python me yeh numpy par chalta tha aur numpy na ho toh poora
 * HRR hissa band ho jata tha (sirf FTS bachta tha). Android par
 * numpy nahi hai, par phase algebra saada DoubleArray hisaab
 * hai — isliye yaha wohi hisaab shudh Kotlin me hai aur HRR
 * hamesha uplabdh hai. Blob format bhi hu-ba-hu wahi hai
 * ("HRR1" prefix + float32, dim=1 par legacy float64), taaki
 * Python wale store se bane blobs bhi padhe ja saken.
 */
object Hrr {

    private const val TAG = "Hrr"

    private val TWO_PI: Double = 2.0 * Math.PI

    /** Blob ka float32 prefix (asal `_FLOAT32_BLOB_PREFIX`). */
    private val FLOAT32_BLOB_PREFIX = byteArrayOf('H'.code.toByte(), 'R'.code.toByte(), 'R'.code.toByte(), '1'.code.toByte())

    /** encode_fact ke role atoms (asal ROLE_CONTENT / ROLE_ENTITY). */
    const val ROLE_CONTENT: String = "__hrr_role_content__"
    const val ROLE_ENTITY: String = "__hrr_role_entity__"

    /** Default vector aakaar (asal default dim). */
    const val DEFAULT_DIM: Int = 1024

    /**
     * Pakka phase vector: SHA-256 counter blocks
     * ("word:i" -> 16 uint16 LE) -> [0, 2π). hashlib istemal
     * hota hai taaki atoms har platform par ek jaise hon.
     */
    fun encodeAtom(word: String, dim: Int = DEFAULT_DIM): DoubleArray {
        val out = DoubleArray(dim)
        val md = MessageDigest.getInstance("SHA-256")
        val scale = TWO_PI / 65536.0
        var idx = 0
        var block = 0
        while (idx < dim) {
            val digest = md.digest("$word:$block".toByteArray(Charsets.UTF_8))
            var j = 0
            while (j < 16 && idx < dim) {
                val v = (digest[j * 2].toInt() and 0xFF) or
                    ((digest[j * 2 + 1].toInt() and 0xFF) shl 8)
                out[idx] = v * scale
                idx++
                j++
            }
            block++
        }
        return out
    }

    /** Circular convolution = phase jod; natija dono inputs se lagbhag orthogonal. */
    fun bind(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(a.size)
        for (i in a.indices) {
            var v = (a[i] + b[i]) % TWO_PI
            if (v < 0) v += TWO_PI
            out[i] = v
        }
        return out
    }

    /** Circular correlation = phase ghataav; unbind(bind(a, b), a) ≈ b. */
    fun unbind(memory: DoubleArray, key: DoubleArray): DoubleArray {
        val out = DoubleArray(memory.size)
        for (i in memory.indices) {
            var v = (memory[i] - key[i]) % TWO_PI
            if (v < 0) v += TWO_PI
            out[i] = v
        }
        return out
    }

    /** Superposition — circular mean; O(sqrt(dim)) items tak saaf rehta hai. */
    fun bundle(vararg vectors: DoubleArray): DoubleArray {
        require(vectors.isNotEmpty()) { "bundle needs at least one vector" }
        val dim = vectors[0].size
        val out = DoubleArray(dim)
        for (i in 0 until dim) {
            var re = 0.0
            var im = 0.0
            for (v in vectors) {
                re += cos(v[i])
                im += sin(v[i])
            }
            var angle = atan2(im, re) % TWO_PI
            if (angle < 0) angle += TWO_PI
            out[i] = angle
        }
        return out
    }

    /** Phase cosine similarity [-1, 1]; alag vectors par ~0. */
    fun similarity(a: DoubleArray, b: DoubleArray): Double {
        if (a.isEmpty()) return 0.0
        var sum = 0.0
        for (i in a.indices) sum += cos(a[i] - b[i])
        return sum / a.size
    }

    /** encode_text ke strip akshar (asal strip set — retrieval wale _PUNCT se alag). */
    private val TEXT_STRIP_CHARS =
        charArrayOf('.', ',', '!', '?', ';', ':', '"', '\'', '(', ')', '[', ']', '{', '}')

    /** Bag-of-words bundle of token atoms; khaali text -> "__hrr_empty__" atom. */
    fun encodeText(text: String, dim: Int = DEFAULT_DIM): DoubleArray {
        val tokens = text.lowercase().split(Regex("\\s+"))
            .map { it.trim(*TEXT_STRIP_CHARS) }
            .filter { it.isNotEmpty() }
        return if (tokens.isEmpty()) {
            encodeAtom("__hrr_empty__", dim)
        } else {
            bundle(*Array(tokens.size) { i -> encodeAtom(tokens[i], dim) })
        }
    }

    /**
     * bundle(bind(text, ROLE_CONTENT), bind(entity_i, ROLE_ENTITY)...),
     * taaki unbind(fact, bind(entity, ROLE_ENTITY)) ≈ content_vector.
     */
    fun encodeFact(content: String, entities: List<String>, dim: Int = DEFAULT_DIM): DoubleArray {
        val roleContent = encodeAtom(ROLE_CONTENT, dim)
        val roleEntity = encodeAtom(ROLE_ENTITY, dim)
        val parts = ArrayList<DoubleArray>(entities.size + 1)
        parts += bind(encodeText(content, dim), roleContent)
        for (entity in entities) {
            parts += bind(encodeAtom(entity.lowercase(), dim), roleEntity)
        }
        return bundle(*parts.toTypedArray())
    }

    /**
     * Serialize: prefixed float32 (float64 blob ka aadha aakaar).
     * dim=1 par prefixed float32 blob aur raw float64 blob dono
     * 8 bytes ke hote hain — waha legacy float64 likha jata hai
     * taaki [bytesToPhases] saaf padh sake (asal niyam).
     */
    fun phasesToBytes(phases: DoubleArray, dim: Int = phases.size): ByteArray {
        val collides = FLOAT32_BLOB_PREFIX.size + dim * 4 == dim * 8
        return if (collides) {
            val buf = ByteBuffer.allocate(dim * 8).order(ByteOrder.LITTLE_ENDIAN)
            for (v in phases) buf.putDouble(v)
            buf.array()
        } else {
            val buf = ByteBuffer.allocate(FLOAT32_BLOB_PREFIX.size + dim * 4)
                .order(ByteOrder.LITTLE_ENDIAN)
            buf.put(FLOAT32_BLOB_PREFIX)
            for (v in phases) buf.putFloat(v.toFloat())
            buf.array()
        }
    }

    /**
     * Deserialize: prefixed float32 ya legacy raw float64 blob
     * (hamesha DoubleArray deta hai). [dim] diya ho toh prefixed
     * blob jiska aakaar float64 aakaar ke barabar ho (dim=1) use
     * legacy float64 padha jata hai — [phasesToBytes] us aakaar
     * par prefixed blob kabhi likhta hi nahi.
     */
    fun bytesToPhases(data: ByteArray, dim: Int? = null): DoubleArray {
        val plen = FLOAT32_BLOB_PREFIX.size
        val prefixed = data.size >= plen &&
            data.copyOfRange(0, plen).contentEquals(FLOAT32_BLOB_PREFIX)
        if (dim == null) {
            return if (prefixed) {
                val payload = data.size - plen
                require(payload % 4 == 0) { "HRR float32 vector blob has invalid payload byte length: $payload" }
                readFloat32(data, plen, payload / 4)
            } else {
                require(data.size % 8 == 0) { "HRR legacy vector blob has invalid byte length: ${data.size}" }
                readFloat64(data, 0, data.size / 8)
            }
        }
        val float32BlobBytes = plen + dim * 4
        val float64Bytes = dim * 8
        val collides = float32BlobBytes == float64Bytes
        if (!collides && prefixed && data.size == float32BlobBytes) {
            return readFloat32(data, plen, dim)
        }
        if (data.size == float64Bytes) {
            return readFloat64(data, 0, dim)
        }
        if (!prefixed) {
            throw IllegalArgumentException(
                "HRR legacy vector blob has ${data.size} bytes; expected $float64Bytes (float64) for dim=$dim"
            )
        }
        val expected = if (collides) {
            "$float64Bytes (legacy float64)"
        } else {
            "$float32BlobBytes (prefixed float32) or $float64Bytes (legacy float64)"
        }
        throw IllegalArgumentException(
            "HRR vector blob has ${data.size} bytes (${data.size - plen} payload bytes after the float32 prefix); " +
                "expected $expected for dim=$dim"
        )
    }

    private fun readFloat32(data: ByteArray, offset: Int, count: Int): DoubleArray {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(offset)
        val out = DoubleArray(count)
        for (i in 0 until count) out[i] = buf.getFloat().toDouble()
        return out
    }

    private fun readFloat64(data: ByteArray, offset: Int, count: Int): DoubleArray {
        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        buf.position(offset)
        val out = DoubleArray(count)
        for (i in 0 until count) out[i] = buf.getDouble()
        return out
    }

    /** SNR = sqrt(dim / n_items) (khaali par anant); 2.0 se neeche chetaavni. */
    fun snrEstimate(dim: Int, nItems: Int): Double {
        val snr = if (nItems > 0) sqrt(dim.toDouble() / nItems) else Double.POSITIVE_INFINITY
        if (snr < 2.0) {
            Log.w(
                TAG,
                "HRR storage near capacity: SNR=%.2f (dim=%d, n_items=%d). ".format(snr, dim, nItems) +
                    "Retrieval accuracy may degrade. Consider increasing dim or reducing stored items."
            )
        }
        return snr
    }

}
