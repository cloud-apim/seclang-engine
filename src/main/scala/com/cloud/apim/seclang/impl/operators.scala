package com.cloud.apim.seclang.impl.engine

import com.cloud.apim.libinjection.LibInjection
import com.cloud.apim.seclang.impl.utils.{ByteRangeValidator, EncodingHelper, IpMatch, PatternSearch}
import com.cloud.apim.seclang.model.{Operator, RuntimeState, SecLangIntegration}
import com.idealista.tlsh.TLSH
import com.idealista.tlsh.digests.DigestBuilder
import play.api.libs.json.{JsArray, JsString, Json}

import scala.util.Try

object EngineOperators {

  private def unimplementedOperator(op: String, integration: SecLangIntegration): Boolean = {
    integration.logDebug("unimplemented operator: " + op)
    false
  }

  private def unsupportedOperator(op: String, integration: SecLangIntegration): Boolean = {
    integration.logDebug("unsupported operator: " + op)
    false
  }

  private def unsupportedV3Operator(op: String, integration: SecLangIntegration): Boolean = {
    integration.logDebug("unsupported operator in v3: " + op)
    false
  }

  /** Whether a pattern is found, with what it matched kept for the actions of the rule. */
  private def matchPattern(ruleId: Int, value: String, state: RuntimeState, integration: SecLangIntegration)(search: => Iterable[List[String]]): Boolean = {
    try {
      val startNanos = System.nanoTime()
      val matches = search
      val elapsedMs = (System.nanoTime() - startNanos) / 1000000L
      if (elapsedMs > 10000) {
        integration.logError(s"rule ${ruleId} match took: ${elapsedMs} ms for value length of ${value.length}")
      }
      matches.foreach { groups =>
        state.txMap.put("MATCHED_VAR".toLowerCase, groups.head)
        state.txMap.put("MATCHED_VAR".toUpperCase, groups.head)
        state.txMap.put("MATCHED_LIST", Json.stringify(JsArray(groups.tail.map(JsString(_)))))
      }
      matches.nonEmpty
    } catch {
      case _: Throwable => false
    }
  }

  def evalOperator(ruleId: Int, op: Operator, value: String, files: Map[String, String], state: RuntimeState, integration: SecLangIntegration): Boolean = op match {
    // https://github.com/owasp-modsecurity/ModSecurity/wiki/Reference-Manual-%28v3.x%29#user-content-Operators
    case Operator.Negated(oop)         => !evalOperator(ruleId, oop, value, files, state, integration)
    case Operator.UnconditionalMatch() => true
    case Operator.Contains(x)          => value.contains(state.evalTxExpressions(x))
    case Operator.Streq(x)             => value == state.evalTxExpressions(x)
    case Operator.Pm(xs)               => state.evalTxExpressions(xs).split(" ").exists(it => value.toLowerCase().contains(it.toLowerCase))
    case Operator.Rx(pattern) =>
      matchPattern(ruleId, value, state, integration)(PatternSearch.of(state.evalTxExpressions(pattern)).first(value))
    case Operator.BeginsWith(x) => value.startsWith(state.evalTxExpressions(x))
    case Operator.ContainsWord(x) => value.contains(state.evalTxExpressions(x).split(" ").filterNot(_.isEmpty).headOption.getOrElse(""))
    case Operator.EndsWith(x) => value.endsWith(state.evalTxExpressions(x))
    case Operator.Eq(x) => scala.util.Try(value.toInt).getOrElse(0) == scala.util.Try(state.evalTxExpressions(x).toInt).getOrElse(0)
    case Operator.Ge(x) => scala.util.Try(value.toInt).getOrElse(0) >= scala.util.Try(state.evalTxExpressions(x).toInt).getOrElse(0)
    case Operator.Gt(x) => scala.util.Try(value.toInt).getOrElse(0) > scala.util.Try(state.evalTxExpressions(x).toInt).getOrElse(0)
    case Operator.Le(x) => scala.util.Try(value.toInt).getOrElse(0) <= scala.util.Try(state.evalTxExpressions(x).toInt).getOrElse(0)
    case Operator.Lt(x) => scala.util.Try(value.toInt).getOrElse(0) < scala.util.Try(state.evalTxExpressions(x).toInt).getOrElse(0)
    case Operator.StrMatch(x) => value.toLowerCase.contains(state.evalTxExpressions(x).toLowerCase)
    case Operator.Within(x) =>
      val expr = state.evalTxExpressions(x).toLowerCase().split(" ")
      val v = value.toLowerCase
      if (v.isEmpty) {
        return false
      }
      expr.contains(v)
    case Operator.PmFromFile(xs) => {
      val fileName = state.evalTxExpressions(xs)
      files.get(fileName) match {
        case None => false
        case Some(file) => {
          file
            .linesIterator
            .filter(_.trim.nonEmpty)
            .filterNot(_.startsWith("#"))
            .exists { ex =>
              //ex.split(" ").exists(it => value.toLowerCase().contains(it.toLowerCase))
              value.toLowerCase().contains(ex.toLowerCase)
            }
        }
      }
    }
    case Operator.ValidateByteRange(x) => ByteRangeValidator.validateByteRange(value, x)
    // the address under test first, the list second: the other way round a CIDR never matched
    case Operator.IpMatch(x) => IpMatch.ipMatch(value, x)
    case Operator.IpMatchFromFile(xs) => {
      val fileName = state.evalTxExpressions(xs)
      files.get(fileName) match {
        case None => false
        case Some(file) => {
          file
            .linesIterator
            .filter(_.trim.nonEmpty)
            .filterNot(_.startsWith("#"))
            //.exists(ex => ex.split(" ").exists(it => IpMatch.ipMatch(it, value)))
            .exists(ex => IpMatch.ipMatch(value, ex))
        }
      }
    }
    case Operator.DetectXSS(x) => LibInjection.isXSS(state.evalTxExpressions(value))
    case Operator.DetectSQLi(x) => LibInjection.isSQLi(state.evalTxExpressions(value))
    case Operator.ValidateUrlEncoding(x) => !EncodingHelper.validateUrlEncoding(value)
    case Operator.ValidateUtf8Encoding(x) => !EncodingHelper.validateUtf8Encoding(value)
    case Operator.FuzzyHash(xs) => {
      val parts = xs.split(" ")
      val score = parts(1).toInt
      val fileName = state.evalTxExpressions(parts(0))
      files.get(fileName) match {
        case None => false
        case Some(file) => {
          val tlsh1 = new TLSH(value).hash()
          val dg1 = new DigestBuilder().withHash(tlsh1).build()
          val tlsh2 = new TLSH(file).hash()
          val dg2 = new DigestBuilder().withHash(tlsh2).build()
          val difference = dg2.calculateDifference(dg1, true)
          difference <= score
        }
      }
    }
    case Operator.RxGlobal(pattern) =>
      matchPattern(ruleId, value, state, integration)(PatternSearch.of(state.evalTxExpressions(pattern)).all(value))
    case Operator.GeoLookup(_) => {
      // the database is the host's: no answer, or a failing one, is simply not a match
      val location = try {
        integration.geoLookup(value.trim)
      } catch {
        case t: Throwable =>
          integration.logError(s"geoLookup failed for '$value': ${t.getMessage}")
          None
      }
      location match {
        case Some(fields) if fields.nonEmpty =>
          state.geoMap.clear()
          fields.foreach { case (k, v) => state.geoMap.put(k.toLowerCase, v) }
          true
        case _ => false
      }
    }
    case Operator.Rbl(x) => {
      // the resolver is the host's, and so is the decision to fail open: an error is not a listing
      try {
        integration.rblLookup(value.trim, state.evalTxExpressions(x).trim)
      } catch {
        case t: Throwable =>
          integration.logError(s"rbl lookup failed for '$value' in '$x': ${t.getMessage}")
          false
      }
    }
    ////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
    case Operator.VerifyCC(x) => unsupportedOperator("verifyCC", integration)
    case Operator.VerifyCPF(x) => unsupportedOperator("verifyCPF", integration)
    case Operator.VerifySSN(x) => unsupportedOperator("verifySSN", integration)
    case Operator.ValidateDTD(x) => unsupportedOperator("validateDTD", integration)
    case Operator.ValidateSchema(x) => unsupportedOperator("validateSchema", integration)
    case Operator.InspectFile(x) => unsupportedOperator("inspectFile", integration)
    ////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
    case Operator.ValidateHash(x) => unsupportedV3Operator("validateHash", integration)
    case Operator.Rsub(x) => unsupportedV3Operator("rsub", integration)
    case Operator.GsbLookup(x) => unsupportedV3Operator("gsbLookup", integration)
    ////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
    case _ =>
      // unsupported operator => "safe false"
      integration.logError("unknown operator: " + op)
      false
  }
}
