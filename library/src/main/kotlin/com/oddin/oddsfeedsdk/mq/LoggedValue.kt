package com.oddin.oddsfeedsdk.mq

/**
 * A value that came from outside, made safe to write into one line of a log: every control character
 * and the Unicode line and paragraph separators become `?`, so the value cannot start a line of its
 * own, and a value longer than [MAX_LENGTH] characters is cut and says so.
 */
internal object LoggedValue {
    const val MAX_LENGTH = 256
    const val CUT_MARK = "...(cut)"

    private const val LINE_SEPARATOR = '\u2028'
    private const val PARAGRAPH_SEPARATOR = '\u2029'

    fun oneLine(value: String): String {
        val cut = value.length > MAX_LENGTH
        // a surrogate pair is not cut in the middle
        val end = if (cut && Character.isHighSurrogate(value[MAX_LENGTH - 1])) MAX_LENGTH - 1 else MAX_LENGTH
        val kept = if (cut) value.substring(0, end) else value
        val safe = StringBuilder(kept.length + CUT_MARK.length)
        for (char in kept) {
            safe.append(
                if (Character.isISOControl(char) || char == LINE_SEPARATOR || char == PARAGRAPH_SEPARATOR) '?' else char
            )
        }
        return if (cut) safe.append(CUT_MARK).toString() else safe.toString()
    }
}
