package com.cloud.apim.seclang.test

import com.cloud.apim.seclang.model.Disposition._
import com.cloud.apim.seclang.model._
import com.cloud.apim.seclang.scaladsl.SecLang

class SecLangSetVarTest extends munit.FunSuite {

  private def evaluate(rules: String, args: (String, String)*): EngineResult = {
    val loaded = SecLang.parse(rules + "\nSecRuleEngine On\n").fold(err => throw err.throwable, identity)
    val engine = SecLang.engine(SecLang.compile(loaded), integration = new NoLogSecLangIntegration())
    engine.evaluate(RequestContext(
      method = "GET",
      uri = "/",
      headers = Headers(Map("Host" -> List("www.example.com"))),
      query = args.toList.groupBy(_._1).map { case (name, values) => (name, values.map(_._2)) }
    ))
  }

  // refuses the request, with the variable as its message
  private def show(variable: String): String =
    s"""SecRule REQUEST_URI "@unconditionalMatch" "id:100,phase:1,deny,status:403,msg:'$variable is %{tx.$variable}'""""

  private def shown(rules: String, variable: String, args: (String, String)*): Option[String] =
    evaluate(rules + "\n" + show(variable), args: _*).disposition match {
      case Block(403, msg, Some(100)) => msg.map(_.stripPrefix(s"$variable is "))
      case _                          => None
    }

  // the way the CRS compares two captures: each writes a variable, the same one when they are equal
  private val pairs =
    """
      |SecAction "id:1,phase:1,pass,nolog,setvar:'tx.counter=0'"
      |SecRule ARGS "@rx ^(\w+)=(\w+)$" \
      |    "id:2,\
      |    phase:1,\
      |    pass,\
      |    capture,\
      |    nolog,\
      |    setvar:'tx.pair_%{tx.counter}_%{TX.1}=1',\
      |    setvar:'tx.pair_%{tx.counter}_%{TX.2}=+1',\
      |    setvar:'tx.counter=+1'"
      |SecRule TX:/^pair_\d*_/ "@eq 2" "id:3,phase:1,deny,status:403,msg:'%{MATCHED_VAR_NAME}'"
      |""".stripMargin

  test("a name can have text between and after its macros") {
    assertEquals(evaluate(pairs, "a" -> "x=x").disposition, Block(403, Some("TX:pair_0_x"), Some(3)))
    assertEquals(evaluate(pairs, "a" -> "x=y").disposition, Continue)
    // the underscore keeps 1 and 11 apart from 11 and 1
    assertEquals(evaluate(pairs, "a" -> "a_b=a_c").disposition, Continue)
    val dashes = "SecAction \"id:1,phase:1,pass,nolog,setvar:'tx.n=7',setvar:'tx.a-%{tx.n}-b_%{tx.n}_=ok'\""
    assertEquals(shown(dashes, "a-7-b_7_"), Some("ok"))
  }

  test("a rule on a pattern of TX variables reports the one it matched") {
    val result = evaluate(pairs, "a" -> "x=y", "b" -> "z=z", "c" -> "t=u")
    result.disposition match {
      case Block(403, Some(name), Some(3)) => assert(name.matches("TX:pair_[012]_z"), name)
      case other                           => fail(other.toString)
    }
  }

  test("what a macro puts in a value is not an operator") {
    val copy = """SecRule ARGS "@unconditionalMatch" "id:1,phase:1,pass,nolog,setvar:'tx.copy=<%{MATCHED_VAR}>'""""
    List("a=+b", "a=-b", "a+=1", "a-=1", "=", "a=b=c", "Abc").foreach { value =>
      assertEquals(shown(copy, "copy", "a" -> value), Some(s"<$value>"))
    }
    val names = """SecRule ARGS "@unconditionalMatch" "id:1,phase:1,pass,nolog,setvar:'tx.log=in %{MATCHED_VAR_NAME}'""""
    assertEquals(shown(names, "log", "x=+1" -> "v"), Some("in ARGS:x=+1"))
  }

  test("what a macro puts in a name is not the end of the name") {
    val count =
      """
        |SecRule ARGS_NAMES "@unconditionalMatch" "id:1,phase:1,pass,nolog,setvar:'tx.seen_%{MATCHED_VAR}=+1'"
        |SecRule TX:/^seen_/ "@eq 2" "id:2,phase:1,deny,status:403,msg:'%{MATCHED_VAR_NAME}'"
        |""".stripMargin
    assertEquals(evaluate(count, "a=1" -> "v", "a=2" -> "v").disposition, Continue)
    assertEquals(evaluate(count, "a=+1" -> "v", "a=+1" -> "w").disposition, Block(403, Some("TX:seen_a=+1"), Some(2)))
  }

  test("setvar sets, adds and subtracts") {
    def after(actions: String) = shown(s"""SecAction "id:1,phase:1,pass,nolog,$actions"""", "n")
    assertEquals(after("setvar:tx.n=5"), Some("5"))
    assertEquals(after("setvar:'tx.n=5',setvar:'tx.n=+3'"), Some("8"))
    assertEquals(after("setvar:'tx.n=5',setvar:'tx.n=-3'"), Some("2"))
    assertEquals(after("setvar:'tx.n=+3'"), Some("3"))
    assertEquals(after("setvar:'tx.m=4',setvar:'TX.N=+%{tx.m}',setvar:'tx.n=+%{tx.m}'"), Some("8"))
    assertEquals(after("setvar:'tx.n=5',setvar:'tx.n=+x'"), Some("5"))
  }
}
