package com.dublor.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.TimeUnit

object EdgeTtsClient {
    private const val TRUSTED_CLIENT_TOKEN = "6A5AA1D4EAFF4E9FB37E23D68491D6F4"
    private const val CHROMIUM_FULL_VERSION = "155.0.4283.45"
    private const val CHROMIUM_MAJOR_VERSION = "155"
    private const val SEC_MS_GEC_VERSION = "2-$CHROMIUM_FULL_VERSION"
    private const val WIN_EPOCH_SECONDS = 11644473600L
    private const val SEC_MS_GEC_WINDOW = 300L

    @Volatile
    private var clockSkewMs: Long = 0L

    private val secureRandom = SecureRandom()

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    // --- Sec-MS-GEC v2 (Custom SHA-256 + CS64) ---
    private const val SHA256_ADJUSTMENT = 0xC9DC06A7.toInt()
    private const val SIGMA0_ADJUSTMENT = 0x059C0B80
    private const val SIGMA1_ADJUSTMENT = 0x000B92C0
    private const val CS64_FACTOR = 0x82893933.toInt()
    private const val CS64_ADJUSTMENT0 = 0xF2F90B1A.toInt()
    private const val CS64_ADJUSTMENT1 = 0x0B1A0000

    private val SHA256_INITIAL = intArrayOf(
        0x6A09E667, 0xBB67AE85.toInt(), 0x3C6EF372, 0xA54FF53A.toInt(),
        0x510E527F, 0x9B05688C.toInt(), 0x1F83D9AB, 0x5BE0CD19
    )

    private val SHA256_STATE = intArrayOf(
        0xFD9FBEA2.toInt(), 0x91243CE7.toInt(), 0xBE499094.toInt(), 0xCD2E1E0A.toInt(),
        0x6C006F49, 0x04BD35AB, 0xFEB0A7E4.toInt(), 0x03EFFBD2
    )

    private val SHA256_SCHEDULE = intArrayOf(
        0xEB24BF9E.toInt(), 0x1558691F, 0xA0C09EE2.toInt(), 0x0CFA32BA,
        0xA622EE8C.toInt(), 0xD1DD9491.toInt(), 0xC0DD25A0.toInt(), 0xF9E70AB6.toInt(),
        0xF0C31573.toInt(), 0x7058CE4E, 0x7188E606, 0x00E5AB33,
        0xD258B060.toInt(), 0x72766564
    )

    private val SHA256_ROUND_CONSTANTS = intArrayOf(
        0x428A2F98, 0x71374491, 0xB5C0FBCF.toInt(), 0xE9B5DBA5.toInt(),
        0x3956C25B, 0x59F111F1, 0x923F82A4.toInt(), 0xAB1C5ED5.toInt(),
        0xD807AA98.toInt(), 0x12835B01, 0x243185BE, 0x550C7DC3,
        0x72BE5D74, 0x80DEB1FE.toInt(), 0x9BDC06A7.toInt(), 0xC19BF174.toInt(),
        0xE49B69C1.toInt(), 0xEFBE4786.toInt(), 0x0FC19DC6, 0x240CA1CC,
        0x2DE92C6F, 0x4A7484AA, 0x5CB0A9DC, 0x76F988DA,
        0x983E5152.toInt(), 0xA831C66D.toInt(), 0xB00327C8.toInt(), 0xBF597FC7.toInt(),
        0xC6E00BF3.toInt(), 0xD5A79147.toInt(), 0x06CA6351, 0x14292967,
        0x27B70A85, 0x2E1B2138, 0x4D2C6DFC, 0x53380D13,
        0x650A7354, 0x766A0ABB, 0x81C2C92E.toInt(), 0x92722C85.toInt(),
        0xA2BFE8A1.toInt(), 0xA81A664B.toInt(), 0xC24B8B70.toInt(), 0xC76C51A3.toInt(),
        0xD192E819.toInt(), 0xD6990624.toInt(), 0xF40E3585.toInt(), 0x106AA070,
        0x19A4C116, 0x1E376C08, 0x2748774C, 0x34B0BCB5,
        0x391C0CB3, 0x4ED8AA4A, 0x5B9CCA4F, 0x682E6FF3,
        0x748F82EE, 0x78A5636F, 0x84C87814.toInt(), 0x8CC70208.toInt(),
        0x90BEFFFA.toInt(), 0xA4506CEB.toInt(), 0xBEF9A3F7.toInt(), 0xC67178F2.toInt()
    )

    private val SHA256_BLOCK_CONSTANTS = SHA256_ROUND_CONSTANTS.clone().apply {
        this[14] = SHA256_ADJUSTMENT
    }

    private val CS64_COEFFICIENTS = arrayOf(
        intArrayOf(0xE82E91B1.toInt(), 0xB32700D0.toInt()),
        intArrayOf(0x44DE24C6, 0x88DFF51D.toInt()),
        intArrayOf(0x3BEB65BC, 0x29514038),
        intArrayOf(0xC89C5933.toInt(), 0xB328CBDF.toInt()),
        intArrayOf(0x8D1EC211.toInt(), 0xD405B4D5.toInt()),
        intArrayOf(0x314EF5D5, 0x26E55F3C),
        intArrayOf(0xE92491B1.toInt(), 0x607801C6),
        intArrayOf(0xF0A5B9D5.toInt(), 0x82B2C1FB.toInt()),
        intArrayOf(0x06064CF3, 0xFA51A3DA.toInt()),
        intArrayOf(0xDA79FA60.toInt(), 0x207CC464),
        intArrayOf(0xBED20560.toInt(), 0x3C3C74F3),
        intArrayOf(0x89F9C9F8.toInt(), 0xD2D14B61.toInt()),
        intArrayOf(0x35FA38C6, 0xBB04A2C1.toInt()),
        intArrayOf(0xCB49E3C6.toInt(), 0xC5626167.toInt())
    )

    private fun rotr(x: Int, n: Int): Int = (x ushr n) or (x shl (32 - n))
    private fun rol16(x: Int): Int = (x shl 16) or (x ushr 16)
    private fun sigma0(x: Int): Int = rotr(x, 7) xor rotr(x, 18) xor (x ushr 3)
    private fun sigma1(x: Int): Int = rotr(x, 17) xor rotr(x, 19) xor (x ushr 10)
    private fun bigSigma0(x: Int): Int = rotr(x, 2) xor rotr(x, 13) xor rotr(x, 22)
    private fun bigSigma1(x: Int): Int = rotr(x, 6) xor rotr(x, 11) xor rotr(x, 25)
    private fun ch(x: Int, y: Int, z: Int): Int = z xor (x and (y xor z))
    private fun maj(x: Int, y: Int, z: Int): Int = (x and y) or (z and (x or y))

    private fun expandSchedule(words: IntArray, firstWord: Int) {
        for (i in firstWord until 64) {
            words[i] = sigma1(words[i - 2]) + words[i - 7] + sigma0(words[i - 15]) + words[i - 16]
        }
    }

    private fun sha256Rounds(state: IntArray, words: IntArray, firstRound: Int): IntArray {
        var a = state[0]
        var b = state[1]
        var c = state[2]
        var d = state[3]
        var e = state[4]
        var f = state[5]
        var g = state[6]
        var h = state[7]
        val constants = if (firstRound == 14) SHA256_BLOCK_CONSTANTS else SHA256_ROUND_CONSTANTS

        for (i in firstRound until 64) {
            val t1 = h + bigSigma1(e) + ch(e, f, g) + constants[i] + words[i]
            val t2 = bigSigma0(a) + maj(a, b, c)
            h = g
            g = f
            f = e
            e = d + t1
            d = c
            c = b
            b = a
            a = t1 + t2
        }
        return intArrayOf(a, b, c, d, e, f, g, h)
    }

    private fun sha256Midstate(salt: ByteArray): IntArray {
        val words = IntArray(64)
        words[14] = ((salt[0].toInt() and 0xFF) shl 16) or
            ((salt[1].toInt() and 0xFF) shl 8) or
            (salt[2].toInt() and 0xFF)
        words[15] = ((salt[3].toInt() and 0xFF) shl 24) or
            ((salt[4].toInt() and 0xFF) shl 16) or
            ((salt[5].toInt() and 0xFF) shl 8) or
            (salt[6].toInt() and 0xFF)

        for (i in 16 until 30) {
            var value = SHA256_SCHEDULE[i - 16]
            if (i - 2 >= 14) {
                var s = sigma1(words[i - 2])
                if (i == 16) s = s xor SIGMA1_ADJUSTMENT
                value += s
            }
            if (i - 7 >= 14) {
                value += words[i - 7]
            }
            if (i - 15 >= 14) {
                var s = sigma0(words[i - 15])
                if (i == 29) s = s xor SIGMA0_ADJUSTMENT
                value += s
            }
            words[i] = value
        }

        words[30] = sigma1(words[28]) + words[23] + sigma0(words[15]) + words[14] +
            SHA256_ADJUSTMENT - SHA256_ROUND_CONSTANTS[14]

        expandSchedule(words, 31)
        val working = sha256Rounds(SHA256_STATE, words, 14)
        return IntArray(8) { i -> SHA256_INITIAL[i] + working[i] }
    }

    private fun secTokenSha256(data: ByteArray): ByteArray {
        val length = 57 + data.size
        val padZeros = ((55 - length) % 64 + 64) % 64
        val padded = ByteArray(data.size - 7 + 1 + padZeros + 8)
        System.arraycopy(data, 7, padded, 0, data.size - 7)
        padded[data.size - 7] = 0x80.toByte()
        val bitLen = length.toLong() * 8L
        val lenOffset = padded.size - 8
        for (i in 0 until 8) {
            padded[lenOffset + i] = ((bitLen ushr (56 - i * 8)) and 0xFF).toByte()
        }

        val state = sha256Midstate(data.copyOfRange(0, 7))
        val words = IntArray(64)
        var offset = 0
        while (offset < padded.size) {
            for (i in 0 until 16) {
                val p = offset + i * 4
                words[i] = ((padded[p].toInt() and 0xFF) shl 24) or
                    ((padded[p + 1].toInt() and 0xFF) shl 16) or
                    ((padded[p + 2].toInt() and 0xFF) shl 8) or
                    (padded[p + 3].toInt() and 0xFF)
            }
            expandSchedule(words, 16)
            val working = sha256Rounds(state, words, 0)
            for (i in 0 until 8) {
                state[i] += working[i]
            }
            offset += 64
        }

        val digest = ByteArray(32)
        val bb = ByteBuffer.wrap(digest).order(ByteOrder.BIG_ENDIAN)
        for (w in state) bb.putInt(w)
        return digest
    }

    private fun wordsLE4Even(data: ByteArray): IntArray {
        val paddedLen = data.size + ((4 - (data.size % 4)) % 4)
        val wordCount = paddedLen / 4
        val finalCount = if (wordCount % 2 == 1) wordCount + 1 else wordCount
        val words = IntArray(finalCount)
        for (i in 0 until wordCount) {
            val base = i * 4
            var w = 0
            for (b in 0 until 4) {
                if (base + b < data.size) {
                    w = w or ((data[base + b].toInt() and 0xFF) shl (b * 8))
                }
            }
            words[i] = w
        }
        return words
    }

    private fun secCS64Digest(data: ByteArray, digest: ByteArray): IntArray {
        val bb = ByteBuffer.wrap(digest).order(ByteOrder.LITTLE_ENDIAN)
        val keyA = bb.getInt(0) or 1
        val keyB = bb.getInt(4) or 1
        val factors = intArrayOf(keyA * CS64_FACTOR, keyB * CS64_FACTOR)

        val prefixed = ByteArray(data.size + 1)
        prefixed[0] = 0
        System.arraycopy(data, 0, prefixed, 1, data.size)
        val words = wordsLE4Even(prefixed)

        val total = CS64_COEFFICIENTS.size + words.size
        val terms = IntArray(total)
        val offsets = IntArray(total)

        for (i in CS64_COEFFICIENTS.indices) {
            terms[i] = CS64_COEFFICIENTS[i][0] * factors[i % 2]
            offsets[i] = CS64_COEFFICIENTS[i][1]
        }

        val baseIdx = CS64_COEFFICIENTS.size
        for (i in words.indices) {
            val word = words[i]
            val key = if (i % 2 == 1) keyB else keyA
            var off = if (i % 2 == 1) {
                rol16(word) * 0xC31713DB.toInt()
            } else {
                rol16(word) * 0xEF0569FB.toInt()
            }
            var term = word * key
            if (i == 0) {
                term += CS64_ADJUSTMENT0 * factors[0]
                off += CS64_ADJUSTMENT1
            }
            terms[baseIdx + i] = term
            offsets[baseIdx + i] = off
        }

        var swapAcc = 0
        var swapLast = 0
        var state = 0
        var acc = 0

        var i = 0
        while (i < total) {
            val x = terms[i]
            val y = terms[i + 1]

            var t = rol16(offsets[i] + x)
            var q = t * 0x76F50F34
            swapAcc += rol16(q) * 0xC3EFEA97.toInt() + q

            t = rol16(offsets[i + 1] + y)
            q = t * 0x1881CE3C
            swapLast = rol16(q) * 0x35BD1EC9 + q
            swapAcc += swapLast

            state = state * keyA + x
            state = rol16(state) * 0xCF98B111.toInt()
            state = rol16(state) * 0x87085B9F.toInt()
            state = rol16(state) * 0x12CEB96D
            state = rol16(state) * 0x257E1D83
            acc += state

            t = state * keyB + y
            t = rol16(t) * 0xA27416F5.toInt()
            t = rol16(t) * 0xD38396FF.toInt()
            state = rol16(rol16(t) * 0x7C932B89) * 0xBFA49F69.toInt()
            acc += state

            i += 2
        }

        return intArrayOf(state xor swapLast, acc xor swapAcc)
    }

    private fun bytesToHexUpper(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format(Locale.US, "%02X", b))
        }
        return sb.toString()
    }

    private fun generateSecMsGecV2(): String {
        val nowSec = (System.currentTimeMillis() + clockSkewMs) / 1000L
        var seconds = nowSec + WIN_EPOCH_SECONDS
        seconds -= seconds % SEC_MS_GEC_WINDOW
        val ticks = seconds * 10_000_000L
        val input = "$ticks$TRUSTED_CLIENT_TOKEN".toByteArray(Charsets.US_ASCII)
        val digest = secTokenSha256(input)
        val cs64 = secCS64Digest(input, digest)

        val cs64Bytes = ByteArray(8)
        ByteBuffer.wrap(cs64Bytes).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cs64[0])
            .putInt(cs64[1])

        return "${bytesToHexUpper(cs64Bytes)}-${bytesToHexUpper(digest)}"
    }

    private fun generateMuid(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return bytesToHexUpper(bytes)
    }

    private fun adjustClockSkewFromResponse(response: Response?) {
        val dateHeader = response?.header("Date") ?: return
        try {
            val sdf = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            val serverDate = sdf.parse(dateHeader) ?: return
            clockSkewMs = serverDate.time - System.currentTimeMillis()
        } catch (_: Exception) {
        }
    }

    private fun dateToString(): String {
        val sdf = SimpleDateFormat("EEE MMM dd yyyy HH:mm:ss 'GMT+0000 (Coordinated Universal Time)'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(System.currentTimeMillis() + clockSkewMs))
    }

    private fun escapeXml(text: String): String {
        return text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }

    suspend fun synthesize(text: String, voice: String, rate: String): ByteArray {
        val connId = UUID.randomUUID().toString().replace("-", "")
        val secMsGec = generateSecMsGecV2()
        val url = "wss://speech.platform.bing.com/consumer/speech/synthesize/readaloud/edge/v1" +
            "?TrustedClientToken=$TRUSTED_CLIENT_TOKEN" +
            "&Sec-MS-GEC=$secMsGec" +
            "&Sec-MS-GEC-Version=$SEC_MS_GEC_VERSION" +
            "&ConnectionId=$connId"

        val request = Request.Builder()
            .url(url)
            .header("Pragma", "no-cache")
            .header("Cache-Control", "no-cache")
            .header("Origin", "chrome-extension://jdiccldimpdaibmpdkjnbmckianbfold")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$CHROMIUM_MAJOR_VERSION.0.0.0 Safari/537.36 Edg/$CHROMIUM_MAJOR_VERSION.0.0.0")
            .header("Accept-Encoding", "gzip, deflate, br, zstd")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Cookie", "muid=${generateMuid()};")
            .build()

        val deferred = CompletableDeferred<ByteArray>()
        val audioOut = ByteArrayOutputStream()
        val reqId = UUID.randomUUID().toString().replace("-", "")
        val timestamp = dateToString()

        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val configMsg = "X-Timestamp:$timestamp\r\n" +
                    "Content-Type:application/json; charset=utf-8\r\n" +
                    "Path:speech.config\r\n\r\n" +
                    """{"context":{"synthesis":{"audio":{"metadataoptions":{"sentenceBoundaryEnabled":"false","wordBoundaryEnabled":"false"},"outputFormat":"audio-24khz-48kbitrate-mono-mp3"}}}}"""
                webSocket.send(configMsg)

                val ssml = "<speak version='1.0' xmlns='http://www.w3.org/2001/10/synthesis' xml:lang='fa-IR'>" +
                    "<voice name='$voice'>" +
                    "<prosody pitch='+0Hz' rate='$rate' volume='+0%'>${escapeXml(text)}</prosody>" +
                    "</voice></speak>"

                val ssmlMsg = "X-RequestId:$reqId\r\n" +
                    "Content-Type:application/ssml+xml\r\n" +
                    "X-Timestamp:${timestamp}Z\r\n" +
                    "Path:ssml\r\n\r\n" +
                    ssml
                webSocket.send(ssmlMsg)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (text.contains("Path:turn.end")) {
                    webSocket.close(1000, "done")
                    if (!deferred.isCompleted) {
                        deferred.complete(audioOut.toByteArray())
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                val arr = bytes.toByteArray()
                if (arr.size > 2) {
                    val headerLen = ((arr[0].toInt() and 0xFF) shl 8) or (arr[1].toInt() and 0xFF)
                    val audioStart = 2 + headerLen
                    if (audioStart < arr.size) {
                        val headerStr = String(arr, 2, headerLen, Charsets.UTF_8)
                        if (headerStr.contains("Path:audio")) {
                            audioOut.write(arr, audioStart, arr.size - audioStart)
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (response?.code == 403) {
                    adjustClockSkewFromResponse(response)
                }
                if (!deferred.isCompleted) {
                    deferred.completeExceptionally(t)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!deferred.isCompleted) {
                    if (audioOut.size() > 0) {
                        deferred.complete(audioOut.toByteArray())
                    } else {
                        deferred.completeExceptionally(RuntimeException("WebSocket closed early: $code $reason"))
                    }
                }
            }
        })

        return try {
            withTimeout(30_000L) {
                deferred.await()
            }
        } catch (e: Exception) {
            ws.cancel()
            throw e
        }
    }
}
