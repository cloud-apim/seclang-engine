package com.cloud.apim.seclang.impl.utils

import com.google.re2j

import java.util.concurrent.ConcurrentHashMap
import java.util.regex.{Pattern => JPattern}
import scala.util.Try

/**
 * Looks for a pattern in a value, in a time that grows with the length of the value and not faster.
 *
 * `java.util.regex` is quick on what requests are usually made of, but it can read the same
 * characters many times. So the characters it reads are counted, and past a limit RE2/J starts the
 * search again. RE2/J is slower on usual values, and reads each character once.
 *
 * RE2/J has no lookaround and no back reference. A pattern it cannot search the same way is left to
 * `java.util.regex` alone, without a limit.
 */
final class PatternSearch private (raw: String) {

  private val backtracking = RegexPool.regex(raw).pattern
  private lazy val linear: Option[re2j.Pattern] =
    Re2Syntax.of(backtracking.pattern).flatMap(p => Try(re2j.Pattern.compile(p, re2j.Pattern.DOTALL)).toOption)

  /** The text and the groups of the first match. A group that is not part of it is null. */
  def first(value: String): Option[List[String]] = search(value, 1).headOption

  /** The text and the groups of each match. */
  def all(value: String): List[List[String]] = search(value, Int.MaxValue)

  private def search(value: String, max: Int): List[List[String]] = {
    val limit = PatternSearch.limit(value)
    try backtrack(new CountedChars(value, limit), max)
    catch {
      // a long value can also be too much for the stack: java.util.regex calls itself for each
      // turn of some loops
      case e @ (TooManyChars | _: StackOverflowError) =>
        linear match {
          case Some(pattern)              => scan(pattern, value, max)
          case None if e.eq(TooManyChars) => backtrack(value, max)
          case None                       => throw e
        }
    }
  }

  private def backtrack(value: CharSequence, max: Int): List[List[String]] = {
    val m = backtracking.matcher(value)
    val found = List.newBuilder[List[String]]
    var n = 0
    while (n < max && m.find()) {
      found += (0 to m.groupCount()).map(i => m.group(i)).toList
      n += 1
    }
    found.result()
  }

  private def scan(pattern: re2j.Pattern, value: String, max: Int): List[List[String]] = {
    val m = pattern.matcher(value)
    val found = List.newBuilder[List[String]]
    var n = 0
    while (n < max && m.find()) {
      found += (0 to m.groupCount()).map(i => m.group(i)).toList
      n += 1
    }
    found.result()
  }
}

object PatternSearch {

  private val searches = new ConcurrentHashMap[String, PatternSearch]()

  def of(pattern: String): PatternSearch = searches.computeIfAbsent(pattern, (p: String) => new PatternSearch(p))

  // how many characters java.util.regex can read
  private def limit(value: String): Long = 10000L + 50L * value.length
}

private object TooManyChars extends RuntimeException("too many characters read", null, false, false)

private final class CountedChars(value: String, limit: Long) extends CharSequence {
  private var read = 0L
  override def length(): Int = value.length
  override def charAt(index: Int): Char = {
    read += 1
    if (read > limit) throw TooManyChars
    value.charAt(index)
  }
  override def subSequence(start: Int, end: Int): CharSequence = value.substring(start, end)
  override def toString: String = value
}

/** Writes a pattern of `java.util.regex` the way RE2/J has to read it to find the same things. */
private object Re2Syntax {

  // $ also matches before a line break that ends the value
  private val end = """(?:(?:\r\n|[\n\r\x{85}\x{2028}\x{2029}])?$)"""
  // \s has the vertical tab, and \v is any vertical space
  private val space = """\s\x0b"""
  private val notSpace = """\x00-\x08\x0e-\x1f\x21-\x{10ffff}"""
  private val vertical = """\n\x0b\f\r\x{85}\x{2028}\x{2029}"""

  private val flags = JPattern.compile("""\(\?([a-zA-Z]*)[-:)]""")

  /** None for the few things both read, but not the same way. RE2/J refuses by itself what it does not know. */
  def of(pattern: String): Option[String] = {
    val out = new StringBuilder(pattern.length + 32)
    val flag = flags.matcher(pattern)
    var multiline = false
    var inClass = false
    var same = true
    var i = 0
    while (i < pattern.length && same) {
      val c = pattern.charAt(i)
      val next = if (i + 1 < pattern.length) pattern.charAt(i + 1) else ' '
      if (c == '\\') {
        i += 2
        next match {
          case 'u' if i + 4 <= pattern.length =>
            out.append("\\x{").append(pattern.substring(i, i + 4)).append('}')
            i += 4
          case 's' => out.append(if (inClass) space else s"[$space]")
          case 'S' => out.append(if (inClass) notSpace else s"[$notSpace]")
          case 'v' => out.append(if (inClass) vertical else s"[$vertical]")
          case 'Q' => same = false
          case _   => out.append(c).append(next)
        }
      } else {
        i += 1
        if (inClass) {
          // a class in a class, or the intersection of two
          if (c == '[' || (c == '&' && next == '&')) same = false
          if (c == ']') inClass = false
          out.append(c)
        } else if (c == '[') {
          inClass = true
          out.append(c)
          if (next == '^') { out.append('^'); i += 1 }
          // a ] that comes first is one of the characters of the class
          if (i < pattern.length && pattern.charAt(i) == ']') { out.append("\\]"); i += 1 }
        } else if (c == '$' && !multiline) {
          out.append(end)
        } else {
          if (c == '(' && flag.region(i - 1, pattern.length).lookingAt()) {
            if (flag.group(1).contains('m')) multiline = true
            // the letter is not the same option
            if (flag.group(1).contains('U')) same = false
          }
          out.append(c)
        }
      }
    }
    if (same) Some(out.toString()) else None
  }
}
