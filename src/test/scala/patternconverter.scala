package com.cloud.apim.seclang.test

import com.cloud.apim.seclang.impl.utils.ModSecurityPatternConverter
import munit.FunSuite

import java.nio.charset.StandardCharsets
import java.util.regex.Pattern

// these patterns used to be written as triple quoted strings containing unicode escapes. scala 2
// resolves those escapes at lex time (even inside triple quotes, and even inside comments) while
// scala 3 does not, so the very same source produced a different string depending on the compiler.
// they are plain string literals now, which every scala version reads the same way. this pins it
// down. mind the comments in this file: on scala 2 a stray backslash-u is a lexer error.
class PatternConverterTest extends FunSuite {

  test("enclosed alphanumerics conversion is compiler independent") {
    val converted = ModSecurityPatternConverter.convert(
      """\x{e2}(?:\x91[\xa0-\xbf]|\x92[\x80-\xbf]|\x93[\x80-\xa9\xab-\xbf])"""
    )
    assertEquals(converted, "[\\u2460-\\u247f\\u2480-\\u24bf\\u24c0-\\u24e9\\u24eb-\\u24ff]")
    // U+2460 CIRCLED DIGIT ONE, inside the converted range
    assert(Pattern.compile(converted).matcher(Character.toString(0x2460)).find())
    // U+2500 BOX DRAWINGS LIGHT HORIZONTAL, just outside it
    assert(!Pattern.compile(converted).matcher(Character.toString(0x2500)).find())
  }

  test("CJK full stop conversion is compiler independent") {
    val converted = ModSecurityPatternConverter.convert("""\x{e3}\x80\x82""")
    assertEquals(converted, "\\u3002")
    // U+3002 IDEOGRAPHIC FULL STOP
    assert(Pattern.compile(converted).matcher(Character.toString(0x3002)).find())
  }

  // each value is the character, then the bytes of its UTF-8 form read as one character per byte
  private def bytesOf(value: String): String =
    new String(value.getBytes(StandardCharsets.UTF_8), StandardCharsets.ISO_8859_1)

  private def finds(pattern: String, value: String): Boolean =
    Pattern.compile(ModSecurityPatternConverter.convert(pattern)).matcher(value).find()

  test("a character written as its UTF-8 bytes is matched as a character, and as these bytes") {
    val quotes = """\x{e2}\x80[\x98\x99]"""
    List(0x2018, 0x2019).map(c => Character.toString(c)).foreach { quote =>
      assert(finds(quotes, s"it${quote}s"), quote)
      assert(finds(quotes, bytesOf(s"it${quote}s")), quote)
    }
    assert(!finds(quotes, Character.toString(0x2017)))
    assert(!finds(quotes, Character.toString(0x201a)))
    val accent = Character.toString(0xb4)
    assert(finds("""^(?:[a-c]|\xc2\xb4){3}$""", s"a${accent}c"))
    assert(finds("""^(?:[a-c]|\xc2\xb4){3}$""", bytesOf(s"a${accent}c")))
    // a range, and a character out of the first 65536
    assert(finds("""^\xc3[\xa0-\xaf]$""", Character.toString(0xe9)))
    assert(!finds("""^\xc3[\xa0-\xaf]$""", Character.toString(0xf4)))
    assert(finds("""^\xf0\x9f\x98\x80$""", new String(Character.toChars(0x1f600))))
  }

  test("bytes that are not the ones of a character are left as they are") {
    List(
      """[\xc2\xb4]""",            // a set of bytes, not a sequence
      """[]\xc2\xb4]""",
      """[^]\xc2\xb4]""",
      """[a[\xc2\xb4]b]""",
      """\xac\xed\x00\x05""",      // the first bytes of a serialized java object
      """\x{bc}[^>\x{bc}\x{be}]*[>\x{be}]""",
      """[a-z\x{80}-\x{ff}]""",
      """\xc2\xb4+""",             // the quantifier is about the last byte
      """\xe2\x80""",              // cut
      """\xc0\x80""",              // overlong
      """\xe0\x80\x80""",
      """\xed\xa0\x80""",          // a surrogate
      """\xf5\x80\x80\x80""",
      """\\xc2\\xb4"""            // no escape at all
    ).foreach { pattern =>
      val converted = ModSecurityPatternConverter.convert(pattern)
      assertEquals(converted, pattern)
    }
  }
}
