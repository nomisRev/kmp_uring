@file:OptIn(ExperimentalAtomicApi::class)

package uring.http

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

// The Date of responses (RFC 9110, 6.6.1) as IMF-fixdate, formatted once a second and shared by all rings, with the
// field line HTTP/1.1 writes. A response gives the time its ring read when it last woke (TcpConnection.epochMillis),
// so it reads no clock: its Date is that of the request it answers, or of the wake after it.
internal class HttpDate(val second: Long) {
    val value = imfFixdate(second)
    val line = "Date: ".encodeToByteArray() + value + "\r\n".encodeToByteArray()
}

private val current = AtomicReference(HttpDate(0))

internal fun httpDate(epochMillis: Long): HttpDate {
    val second = epochMillis.floorDiv(1000L)
    val date = current.load()
    if (date.second == second) return date
    // Rings a second apart replace each other's, a few times at most, as their clocks pass it.
    return HttpDate(second).also { current.store(it) }
}

internal const val IMF_FIXDATE_LENGTH = 29
internal const val DATE_LINE_LENGTH = 6 + IMF_FIXDATE_LENGTH + 2
private const val WEEKDAYS = "ThuFriSatSunMonTueWed" // from 1970-01-01, a Thursday
private const val MONTHS = "JanFebMarAprMayJunJulAugSepOctNovDec"

/** `Sun, 06 Nov 1994 08:49:37 GMT` for the years 0 to 9999. */
internal fun imfFixdate(epochSeconds: Long): ByteArray {
    val days = epochSeconds.floorDiv(86_400L)
    val second = epochSeconds.mod(86_400L).toInt()
    // The civil date of a day count (Howard Hinnant, chrono-Compatible Low-Level Date Algorithms), in eras of 400 years
    // from 0000-03-01.
    val z = days + 719_468
    val era = z.floorDiv(146_097L)
    val dayOfEra = (z - era * 146_097).toInt()
    val yearOfEra = (dayOfEra - dayOfEra / 1460 + dayOfEra / 36_524 - dayOfEra / 146_096) / 365
    val dayOfYear = dayOfEra - (365 * yearOfEra + yearOfEra / 4 - yearOfEra / 100)
    val shiftedMonth = (5 * dayOfYear + 2) / 153
    val day = dayOfYear - (153 * shiftedMonth + 2) / 5 + 1
    val month = if (shiftedMonth < 10) shiftedMonth + 3 else shiftedMonth - 9
    val year = (yearOfEra + era * 400 + if (month <= 2) 1 else 0).toInt()
    require(year in 0..9999) { "year $year" }
    val out = ByteArray(IMF_FIXDATE_LENGTH)
    val weekday = days.mod(7L).toInt()
    for (i in 0 until 3) {
        out[i] = WEEKDAYS[3 * weekday + i].code.toByte()
        out[8 + i] = MONTHS[3 * (month - 1) + i].code.toByte()
    }
    out[3] = ','.code.toByte()
    out[4] = ' '.code.toByte()
    digits(out, 5, day, 2)
    out[7] = ' '.code.toByte()
    out[11] = ' '.code.toByte()
    digits(out, 12, year, 4)
    out[16] = ' '.code.toByte()
    digits(out, 17, second / 3600, 2)
    out[19] = ':'.code.toByte()
    digits(out, 20, second / 60 % 60, 2)
    out[22] = ':'.code.toByte()
    digits(out, 23, second % 60, 2)
    " GMT".encodeToByteArray().copyInto(out, 25)
    return out
}

private fun digits(out: ByteArray, at: Int, value: Int, count: Int) {
    var v = value
    for (i in count - 1 downTo 0) {
        out[at + i] = ('0'.code + v % 10).toByte()
        v /= 10
    }
}
