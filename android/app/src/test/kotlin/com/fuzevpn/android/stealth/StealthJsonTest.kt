package com.fuzevpn.android.stealth

import com.fuzevpn.android.stealth.StealthJson.JsonNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The stealth records are read by this reader on the device and in these tests alike: Android's
 * org.json, lenient, and the JVM's, which is not, would otherwise judge the same bytes differently.
 */
class StealthJsonTest {
    @Test fun readsTheValuesOfRfc8259() {
        val value = StealthJson.parse(""" { "a" : [1, -2.5e3, true, false, null, "x\"\\\/\b\f\n\r\té🌍"], "b": {} } """)
        assertEquals(mapOf(
            "a" to listOf(JsonNumber("1"), JsonNumber("-2.5e3"), true, false, null, "x\"\\/\b\u000C\n\r\té🌍"),
            "b" to emptyMap<String, Any?>(),
        ), value)
        assertEquals(listOf("a", "b"), (value as Map<*, *>).keys.toList())
        assertEquals(443, JsonNumber("443").intOrNull())
        assertEquals(Int.MAX_VALUE, JsonNumber("2147483647").intOrNull())
        for (text in listOf("443.0", "4.43e2", "2147483648", "-0.0", "1e1")) assertNull(text, JsonNumber(text).intOrNull())
    }

    @Test fun refusesWhatAndroidsOrgJsonWouldAccept() {
        val refused = mapOf(
            "duplicate member" to """{"a":1,"a":2}""",
            "data after the value" to """{"a":1} {}""",
            "second value" to """{"a":1},""",
            "single quotes" to """{'a':1}""",
            "unquoted name" to """{a:1}""",
            "comment" to """{"a":1 /* x */}""",
            "semicolon separator" to """{"a":1;"b":2}""",
            "equals separator" to """{"a"=1}""",
            "trailing comma" to """{"a":1,}""",
            "array trailing comma" to """[1,]""",
            "leading zero" to """[01]""",
            "plus sign" to """[+1]""",
            "bare fraction" to """[.5]""",
            "NaN" to """[NaN]""",
            "hexadecimal" to """[0x10]""",
            "unterminated string" to """["a""",
            "raw control character" to "[\"a\tb\"]",
            "unknown escape" to """["\x41"]""",
            "short unicode escape" to """["\u00e"]""",
            "unpaired high surrogate escape" to """["\ud83c"]""",
            "unpaired low surrogate escape" to """["\udf0d"]""",
            "unpaired raw surrogate" to "[\"\uD83C\"]",
            "capitalised literal" to """[True]""",
            "nesting deeper than 8" to "[[[[[[[[[1]]]]]]]]]",
            "empty" to "",
            "whitespace only" to " \n",
            "non-breaking space" to " {}",
            "number longer than 32" to "[${"1".repeat(33)}]",
        )
        // json_syntax stays inside native code: callers report their own code, never this message.
        for ((name, text) in refused) {
            assertEquals(name, "json_syntax",
                assertThrows(name, IllegalArgumentException::class.java) { StealthJson.parse(text) }.message)
        }
        assertEquals(listOf(listOf(listOf(listOf(listOf(listOf(listOf(listOf(JsonNumber("1"))))))))),
            StealthJson.parse("[[[[[[[[1]]]]]]]]"))
    }

    @Test fun writesWhatItReads() {
        val value = linkedMapOf(
            "text" to "quote \" backslash \\ slash / tab \t nul \u0000 \u001f é 🌍",
            "int" to 443,
            "long" to 1_765_000_000_000L,
            "flags" to listOf(true, false, null),
            "number" to JsonNumber("-2.5e3"),
            "nested" to mapOf("empty" to emptyList<Any>()),
        )
        val text = StealthJson.write(value)
        assertEquals("""{"text":"quote \" backslash \\ slash / tab \u0009 nul \u0000 \u001f """ + "é 🌍" +
            """","int":443,"long":1765000000000,"flags":[true,false,null],"number":-2.5e3,"nested":{"empty":[]}}""", text)
        assertEquals(mapOf(
            "text" to value["text"], "int" to JsonNumber("443"), "long" to JsonNumber("1765000000000"),
            "flags" to listOf(true, false, null), "number" to JsonNumber("-2.5e3"), "nested" to mapOf("empty" to emptyList<Any>()),
        ), StealthJson.parse(text))
        assertThrows(IllegalArgumentException::class.java) { StealthJson.write(mapOf("double" to 1.5)) }
        assertThrows(IllegalArgumentException::class.java) { StealthJson.write(mapOf(1 to "name")) }
    }
}
