package com.cloud.apim.seclang.test

import com.cloud.apim.seclang.impl.utils.{PatternSearch, RegexPool, Transformations}
import com.cloud.apim.seclang.model.Disposition._
import com.cloud.apim.seclang.model._
import com.cloud.apim.seclang.scaladsl.SecLang

class PatternSearchTest extends munit.FunSuite {

  // what java.util.regex finds, without a limit
  private def expected(pattern: String, value: String): Option[List[String]] =
    RegexPool.regex(pattern).findFirstMatchIn(value).map(m => (0 to m.groupCount).map(i => m.group(i)).toList)

  private val long = 20000

  private def quick[A](f: => A): A = {
    val start = System.nanoTime()
    val res = f
    val ms = (System.nanoTime() - start) / 1000000L
    assert(ms < 5000, s"took $ms ms")
    res
  }

  test("a usual value gives the text and the groups of the first match") {
    val search = PatternSearch.of("""(?i)(select)\s+(\w+)|(union)""")
    assertEquals(search.first("a SELECT  b, select c"), Some(List("SELECT  b", "SELECT", "b", null)))
    assertEquals(search.first("nothing"), None)
    assertEquals(search.all("select a union select b").map(_.head), List("select a", "union", "select b"))
  }

  test("a long value is searched in a short time") {
    val spaces = " " * long
    assertEquals(quick(PatternSearch.of("""\s+\s*\s*x""").first(spaces)), None)
    assertEquals(quick(PatternSearch.of("""\s+\s*\s*x""").first(spaces + "x")), Some(List(spaces + "x")))
    assertEquals(quick(PatternSearch.of("""(a+)+b""").first("a" * long)), None)
    assertEquals(quick(PatternSearch.of("""(a+)+(b)(c)?""").first("a" * long + "b")), Some(List("a" * long + "b", "a" * long, "b", null)))
    assertEquals(quick(PatternSearch.of("""\s*\s*\s*x""").all(spaces + "x" + spaces + "x").size), 2)
  }

  test("a value too long for the stack of java.util.regex is searched to its end") {
    val value = "ab" * 200000
    assertEquals(PatternSearch.of("""^(?:a|b)*$""").first(value), Some(List(value)))
    assertEquals(PatternSearch.of("""^(?:a|b)*$""").first(value + "c"), None)
  }

  test("both engines find the same thing") {
    // each pattern reads so much of the run that comes before that RE2/J has to end the search
    val run = " " * 3000
    val slow = """\s*\s*\s*"""
    val cases = List(
      "a$" -> List("a", "a\n", "a\r\n", "a\n\n", "ab"),
      "(?m)a$" -> List("a", "a\nb", "ab"),
      "[a\\s]b" -> List("\u000bb", " b", "cb"),
      "a\\sb" -> List("a\u000bb", "a b", "ab"),
      "a\\Sb" -> List("a\u000bb", "a b", "acb"),
      "a[\\S]b" -> List("a\u000bb", "a b", "acb", "a\ud83d\ude00b"),
      "a[^\\Sx]b" -> List("a\u000bb", "a b", "acb", "axb"),
      "a[\\s\\S]b" -> List("a\u000bb", "a b", "acb", "ab"),
      "a[^\\s]b" -> List("a\u000bb", "a b", "acb"),
      "a\\vb" -> List("a\u000bb", "a\nb", "a\u2028b", "a b"),
      "a[\\v ]b" -> List("a\u000bb", "a\nb", "a b", "avb"),
      "[]a]b" -> List("]b", "ab", "b"),
      "[^]a]b" -> List("]b", "ab", "cb"),
      "[$]a" -> List("$a", "a"),
      "\\$a" -> List("$a", "a"),
      "a.b" -> List("a\nb", "ab"),
      "(?i)É?ab" -> List("AB", "éAB"),
      "[\\u2460-\\u2462]" -> List("\u2461", "2"),
      "\\x{e2}\\x80\\x99" -> List("\u2019", "\u00e2\u0080\u0099", "'"),
      "(a)|(b)" -> List("a", "b", "c"),
      "a{2,3}?b" -> List("aab", "aaab", "ab")
    )
    for ((pattern, values) <- cases; value <- values) {
      assertEquals(PatternSearch.of(pattern).first(value), expected(pattern, value), s"$pattern on $value")
      // the run is there once more, for a first search that finds nothing
      val found = quick(PatternSearch.of(slow + "(?:" + pattern + ")").first(run + "_" + run + value))
      assertEquals(found.isDefined, expected(pattern, value).isDefined, s"$pattern after a run, on $value")
      found.foreach(groups => assertEquals(groups.tail, expected(pattern, value).get.tail))
    }
  }

  test("a pattern RE2/J does not have, or reads another way, is left to java.util.regex") {
    // long enough to go past the limit, and short enough to be searched without one
    val run = " " * 200
    val cases = List(
      "a(?!b)" -> List("ab", "ac"),
      "(a)\\1" -> List("aa", "ab"),
      "a++b" -> List("aab", "a"),
      "[a-z&&[^b]]c" -> List("ac", "bc", "&c"),
      "[a[bc]]d" -> List("ad", "bd", "[d", "d"),
      "\\Qa$\\E" -> List("a$", "a")
    )
    for ((pattern, values) <- cases; value <- values) {
      val slow = "\\s*\\s*(?:" + pattern + ")"
      assertEquals(quick(PatternSearch.of(slow).first(run + "_" + value)), expected(slow, run + "_" + value), s"$pattern on $value")
    }
  }

  test("a rule reads the whole value, however long it is") {
    def evaluate(rule: String, value: String): Disposition = {
      val loaded = SecLang.parse(rule + "\nSecRuleEngine On\n").fold(err => throw err.throwable, identity)
      SecLang.engine(SecLang.compile(loaded), integration = new NoLogSecLangIntegration()).evaluate(RequestContext(
        method = "GET",
        uri = "/",
        headers = Headers(Map("Host" -> List("www.example.com"))),
        query = Map("q" -> List(value))
      )).disposition
    }
    for (id <- List(1, 932240, 941170); operator <- List("rx", "rxGlobal")) {
      val rule = s"""SecRule ARGS "@$operator (wor)d" "id:$id,phase:1,capture,deny,status:403,msg:'found'""""
      assertEquals(evaluate(rule, "-" * long + "word"), Block(403, Some("found"), Some(id)), s"$operator in $id")
      assertEquals(evaluate(rule, "-" * long), Continue)
    }
  }

  test("cmdLine reads a long value in a short time") {
    assertEquals(quick(Transformations.cmdLine("a" + " \t\n" * long + "b" + " " * long + "/c" + " " * long + "(D ; /e")), "a b/c(d /e")
    assertEquals(Transformations.cmdLine(""" C^md ,;  "/c"  ( 'x' """), "cmd /c( x")
  }
}
