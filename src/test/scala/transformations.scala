package com.cloud.apim.seclang.test

import com.cloud.apim.seclang.impl.engine.EngineTransformations
import com.cloud.apim.seclang.impl.utils.AsciiBestFit
import com.cloud.apim.seclang.model.NoLogSecLangIntegration
import munit.FunSuite

// mind the characters in this file: they are given by their code, see patternconverter.scala
class TransformationsTest extends FunSuite {

  private def transform(value: String, names: String*): String =
    EngineTransformations.applyTransforms(value, "ARGS", names.toList, new NoLogSecLangIntegration())

  test("urlDecodeUni reads a %uHHHH as the closest ASCII character") {
    assertEquals(transform("%u2018a%u2019 %u201cb%u201d", "urlDecodeUni"), "'a' \"b\"")
    assertEquals(transform("%u00abi%u00bb %u2039i%u203a", "urlDecodeUni"), "<i> <i>")
    assertEquals(transform("caf%u00e9%u00a0%U00C9t%u00E9", "urlDecodeUni"), "cafe Ete")
    assertEquals(transform("%uff1ca%uff1e", "urlDecodeUni"), "<a>")
  }

  test("urlDecodeUni reads the low byte of a %uHHHH that has no close ASCII character") {
    assertEquals(AsciiBestFit.of(0x4e41), None)
    assertEquals(transform("%u4e41%u0042", "urlDecodeUni"), "AB")
    assertEquals(transform("%u20", "urlDecodeUni"), "%u20")
    assertEquals(transform("%uzzzz", "urlDecodeUni"), "%uzzzz")
  }

  test("urlDecodeUni leaves the characters that are not written as %uHHHH") {
    val value = List(0xe9, 0x2019, 0xab).map(c => Character.toString(c)).mkString
    assertEquals(transform("%C3%A9%E2%80%99%C2%AB", "urlDecodeUni"), value)
    assertEquals(transform(value, "urlDecodeUni"), value)
  }

  test("length counts bytes") {
    assertEquals(transform("", "length"), "0")
    assertEquals(transform("gzip, br", "length"), "8")
    // U+212A KELVIN SIGN, three bytes, that lowercase turns into a k
    assertEquals(transform(Character.toString(0x212a) * 40, "length"), "120")
    assertEquals(transform(new String(Character.toChars(0x1f600)), "length"), "4")
  }
}
