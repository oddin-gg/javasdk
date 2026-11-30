package com.oddin.oddsfeedsdk.mq

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class LoggedValueTest {

    @Test
    fun aPlainValueIsUnchanged() {
        assertEquals("", LoggedValue.oneLine(""))
        assertEquals("hi.pre.-.odds_change.-.od:match.2886418.-", LoggedValue.oneLine("hi.pre.-.odds_change.-.od:match.2886418.-"))
        assertEquals("čšž 日本 😀", LoggedValue.oneLine("čšž 日本 😀"))
    }

    @Test
    fun everyControlCharacterAndTheLineAndParagraphSeparatorsBecomeAQuestionMark() {
        // C0, DEL and C1, which are the ISO control characters, and the two separators
        val controls = (0x00..0x1F).toList() + (0x7F..0x9F).toList() + listOf(0x2028, 0x2029)
        for (code in controls) {
            val value = "a" + code.toChar() + "b"
            assertEquals("U+%04X".format(code), "a?b", LoggedValue.oneLine(value))
        }
        assertEquals("a?????b", LoggedValue.oneLine("a\r\n  \u0000b"))
    }

    @Test
    fun aValueOfTheLongestLengthIsKeptAndOneCharacterMoreIsCutWithAMark() {
        val longest = "a".repeat(LoggedValue.MAX_LENGTH)

        assertEquals(256, LoggedValue.MAX_LENGTH)
        assertEquals(longest, LoggedValue.oneLine(longest))
        assertEquals(longest + LoggedValue.CUT_MARK, LoggedValue.oneLine(longest + "a"))
        assertEquals(longest + LoggedValue.CUT_MARK, LoggedValue.oneLine("a".repeat(100_000)))
    }

    @Test
    fun theControlCharactersOfTheKeptPartAreReplacedAndThoseOfTheCutPartAreGone() {
        val value = "\n".repeat(LoggedValue.MAX_LENGTH) + "\r".repeat(10)

        assertEquals("?".repeat(LoggedValue.MAX_LENGTH) + LoggedValue.CUT_MARK, LoggedValue.oneLine(value))
    }

    @Test
    fun aSurrogatePairIsNotCutInTheMiddle() {
        val value = "a".repeat(LoggedValue.MAX_LENGTH - 1) + "😀" + "b"

        val line = LoggedValue.oneLine(value)

        assertEquals("a".repeat(LoggedValue.MAX_LENGTH - 1) + LoggedValue.CUT_MARK, line)
        assertFalse(Character.isHighSurrogate(line[line.length - LoggedValue.CUT_MARK.length - 1]))
    }
}
