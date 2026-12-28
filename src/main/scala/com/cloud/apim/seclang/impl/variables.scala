package com.cloud.apim.seclang.impl.engine

import com.cloud.apim.seclang.impl.utils.{FormUrlEncoded, MultipartVars, RegexPool, SimpleXmlSelector, XmlXPathParser}
import com.cloud.apim.seclang.model.{RequestContext, RuntimeState, SecLangIntegration, Variable}
import play.api.libs.json.{JsArray, JsBoolean, JsNull, JsNumber, JsObject, JsString, JsValue, Json}

import java.nio.charset.StandardCharsets
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import scala.util.{Failure, Success, Try}

object EngineVariables {
  // will be implemented one day
  private def unimplementedVariable(name: String, integration: SecLangIntegration): List[String] = {
    integration.logDebug("unimplemented variable: " + name)
    Nil
  }

  // unsupported because we don't want to support it
  private def unsupportedVariable(name: String, integration: SecLangIntegration): List[String] = {
    integration.logDebug("unsupported variable: " + name)
    Nil
  }

  // unsupported because seclang 3 does not support it anymore
  private def unsupportedV3Variable(name: String, integration: SecLangIntegration): List[String] = {
    integration.logDebug("unsupported variable in V3: " + name)
    Nil
  }

  private def deepMerge(m1: Map[String, List[String]], m2: Map[String, List[String]]): Map[String, List[String]] = {
    (m1.keySet ++ m2.keySet).iterator.map { k =>
      k -> (m1.getOrElse(k, Nil) ++ m2.getOrElse(k, Nil))
    }.toMap
  }

  private def jsToStr(js: JsValue): List[String] = js match {
    case JsString(s) => List(s)
    case JsNull => List("null")
    case JsNumber(s) => List(s.toString())
    case JsBoolean(s) => List(s.toString)
    case o @ JsObject(_) => List(Json.stringify(o))
    case a @ JsArray(_) => List(Json.stringify(a))
  }

  /**
   * The members of a collection, each carrying the name it is known by.
   *
   * `ARGS` resolving to a bare list of values is what left `MATCHED_VAR_NAME` reporting `ARGS:` on
   * every match, and what forced target exclusion to work by comparing *values* — so excluding
   * `ARGS:comment` also stopped the rule from seeing `ARGS:q` whenever the two happened to carry
   * the same string. Names travel with the values from here on.
   */
  private def namedMembers(col: String, source: Map[String, List[String]], key: Option[String]): List[(String, String)] = {
    val selected: Iterable[(String, List[String])] = key match {
      case None => source
      case Some(k) if k.startsWith("/") && k.endsWith("/") =>
        val r = RegexPool.regex(k.substring(1, k.length - 1))
        source.filter { case (n, _) => r.findFirstIn(n).isDefined }
      case Some(k) =>
        source.filter { case (n, _) => n.toLowerCase == k }
    }
    selected.toList.flatMap { case (n, vs) => vs.map(v => (s"$col:$n", v)) }
  }

  private def isPattern(key: String): Boolean = key.startsWith("/") && key.endsWith("/")

  /** The `TX` variables whose name is found by a `/pattern/`. */
  private def txMembers(key: String, state: RuntimeState): List[(String, String)] = {
    // Convert glob-style wildcards to regex and make case-insensitive
    val pattern = key.substring(1, key.length - 1).toLowerCase()
      .replace("*", ".*") // Convert glob wildcard to regex
    val r = RegexPool.regex(s"(?i)$pattern") // Case-insensitive
    state.txMap.toList.filter { case (n, _) => r.findFirstIn(n).isDefined }
  }

  /** A collection whose members are their own names: `ARGS_NAMES`, `REQUEST_HEADERS_NAMES`, … */
  private def nameMembers(col: String, names: Iterable[String]): List[(String, String)] =
    names.toList.map(n => (s"$col:$n", n))

  /**
   * Resolution that keeps the name of whatever it resolved.
   *
   * Only the collections that actually have member names are handled here; everything else falls
   * back to [[resolveVariable]] and is reported under the name the rule declared, which is what
   * ModSecurity does for a scalar like `REQUEST_URI`.
   */
  def resolveNamedVariable(sel: Variable, count: Boolean, negated: Boolean, ctx: RequestContext, debug: Boolean, state: RuntimeState, integration: SecLangIntegration): List[(String, String)] = {
    val (col, key) = sel match {
      case Variable.Simple(name) => (name, None)
      case Variable.Collection(collection, k) => (collection, k.map {
        case kk if kk.startsWith("/") && kk.endsWith("/") => kk
        case kk => kk.toLowerCase()
      })
    }
    val named: Option[List[(String, String)]] = col match {
      case "ARGS"                                => Some(namedMembers(col, ctx.args, key))
      case "ARGS_GET"                            => Some(namedMembers(col, ctx.query, key))
      case "ARGS_POST"                           =>
        ctx.body match {
          case Some(_) if ctx.isXwwwFormUrlEncoded => Some(namedMembers(col, ctx.wwwFormEncodedBody.getOrElse(Map.empty), key))
          case _                                   => Some(List.empty)
        }
      case "REQUEST_HEADERS" | "RESPONSE_HEADERS" => Some(namedMembers(col, ctx.headers.underlying, key))
      case "REQUEST_COOKIES"                     => Some(namedMembers(col, ctx.cookies, key))
      case "MULTIPART_PART_HEADERS"              =>
        ctx.body match {
          case Some(_) if ctx.isMultipartFormData =>
            val headers = ctx.multipartFormDataBody.getOrElse(Map.empty)
            key match {
              // the raw bag is one synthetic entry, so it is reported under the collection itself
              case None => Some(headers.getOrElse("_all_headers", headers.toList.flatMap(_._2)).map(v => (col, v)))
              case _    => Some(namedMembers(col, headers.filterKeys(_ != "_all_headers").toMap, key))
            }
          case _ => Some(List.empty)
        }
      case "ARGS_NAMES"                          => Some(nameMembers(col, ctx.args.flatMap { case (n, vs) => vs.map(_ => n) }))
      case "ARGS_GET_NAMES"                      => Some(nameMembers(col, ctx.query.flatMap { case (n, vs) => vs.map(_ => n) }))
      case "ARGS_POST_NAMES"                     =>
        ctx.body match {
          case Some(_) if ctx.isXwwwFormUrlEncoded =>
            Some(nameMembers(col, ctx.wwwFormEncodedBody.map(_.flatMap { case (n, vs) => vs.map(_ => n) }).getOrElse(Nil)))
          case _ => Some(List.empty)
        }
      case "REQUEST_HEADERS_NAMES" | "RESPONSE_HEADERS_NAMES" => Some(nameMembers(col, ctx.headers.keySet))
      case "REQUEST_COOKIES_NAMES"               => Some(nameMembers(col, ctx.cookies.keySet))
      // a pattern finds variables the rule does not name: each is reported under its own name
      case "TX" if key.exists(isPattern)         => key.map(k => txMembers(k, state).map { case (n, v) => (s"$col:$n", v) })
      case "TX" | "ENV"                          =>
        // already key-addressed, so the declared name is the member name
        None
      case _                                     => None
    }
    named.getOrElse {
      val declared = sel match {
        case Variable.Simple(name)            => name
        case Variable.Collection(name, None)  => name
        case Variable.Collection(name, Some(k)) => s"$name:$k"
      }
      resolveVariable(sel, count, negated, ctx, debug, state, integration).map(v => (declared, v))
    }
  }

  def resolveVariable(sel: Variable, count: Boolean, negated: Boolean, ctx: RequestContext, debug: Boolean, state: RuntimeState, integration: SecLangIntegration): List[String] = {
    // https://github.com/owasp-modsecurity/ModSecurity/wiki/Reference-Manual-%28v3.x%29#user-content-Variables
    val (col, key) = sel match {
      case Variable.Simple(name) => (name, None)
      case Variable.Collection(collection, key) => (collection, key.map {
        case k if k.startsWith("/") && k.endsWith("/") => k
        case k => k.toLowerCase()
      })
    }
    val rawPath = ctx.rawPath
    val path = ctx.path
    val rawQuery = ctx.rawQuery
    // Lazy evaluation: only compute datetime if TIME_* variables are accessed
    lazy val datetime = LocalDateTime.now()
    val res: List[String] = col match {
      case "REQUEST_URI" => List(ctx.uri)
      case "REQUEST_METHOD" => List(ctx.method)
      case "REQUEST_HEADERS" | "RESPONSE_HEADERS" => {
        key match {
          case None =>
            ctx.headers.underlying.values.flatten.toList
          case Some(h) if h.startsWith("/") && h.endsWith("/") =>
            val r = RegexPool.regex(h.substring(1, h.length - 1))
            ctx.headers.underlying.collect {
              case (k, vs) if r.findFirstIn(k).isDefined => vs
            }.flatten.toList
          case Some(h) =>
            ctx.headers.underlying.collect {
              case (k, vs) if k.toLowerCase == h => vs
            }.flatten.toList
        }
      }
      case "ARGS" => {
        val args: Map[String, List[String]] = ctx.args
        key match {
          case None => ctx.flatArgs
          case Some(h) if h.startsWith("/") && h.endsWith("/") =>
            val r = RegexPool.regex(h.substring(1, h.length - 1))
            args.collect {
              case (k, vs) if r.findFirstIn(k).isDefined => vs
            }.flatten.toList
          case Some(h) =>
            args.collect {
              case (k, vs) if k.toLowerCase == h => vs
            }.flatten.toList
        }
      }
      case "ARGS_NAMES" => ctx.args.flatMap { case (name, values) => values.map(_ => name) }.toList
      case "ARGS_COMBINED_SIZE" => List(ctx.flatArgs.map(_.length).sum.toString)
      case "TX" => {
        key match {
          case None => List.empty
          case Some(key) if isPattern(key) => txMembers(key, state).map(_._2)
          case Some(key) => state.txMap.get(key.toLowerCase()).toList
        }
      }
      case "ENV" => key match {
        case None => List.empty
        case Some(h) if h.startsWith("/") && h.endsWith("/") =>
          val r = RegexPool.regex(h.substring(1, h.length - 1))
          state.envMap.collect {
            case (k, vs) if r.findFirstIn(k).isDefined => vs
          }.toList
        case Some(key) => state.envMap.get(key).toList
      }
      case "GEO" => key match {
        case None => state.geoMap.values.toList
        case Some(k) if k.startsWith("/") && k.endsWith("/") =>
          val r = RegexPool.regex(s"(?i)${k.substring(1, k.length - 1)}")
          state.geoMap.collect {
            case (name, v) if r.findFirstIn(name).isDefined => v
          }.toList
        case Some(k) => state.geoMap.get(k).toList
      }
      case "REQUEST_BODY" => {
        if (ctx.isXml) List.empty
        else ctx.body.toList.map(_.utf8String)
      }
      case "RESPONSE_BODY" => ctx.body.toList.map(_.utf8String)
      case "REQUEST_HEADERS_NAMES" | "RESPONSE_HEADERS_NAMES" => ctx.headers.keySet.toList
      case "DURATION" => List((System.currentTimeMillis() - ctx.startTime).toString)
      case "PATH_INFO" => List(path)
      case "QUERY_STRING" => List(rawQuery)
      case "REMOTE_ADDR" => List(ctx.remoteAddr)
      case "REMOTE_HOST" => List(ctx.remoteAddr)
      case "REMOTE_PORT" => List(ctx.remotePort.toString)
      case "REMOTE_USER" => ctx.user.toList
      case "REQUEST_BASENAME" => path.split("/").lastOption.orElse(Some("")).toList
      case "REQUEST_COOKIES" => key match {
        case None =>
          ctx.cookies.values.flatten.toList
        case Some(h) if h.startsWith("/") && h.endsWith("/") =>
          val r = RegexPool.regex(h.substring(1, h.length - 1))
          ctx.cookies.collect {
            case (k, vs) if r.findFirstIn(k).isDefined => vs
          }.flatten.toList
        case Some(h) =>
          ctx.cookies.collect {
            case (k, vs) if k.toLowerCase == h => vs
          }.flatten.toList
      }
      case "REQUEST_COOKIES_NAMES" => ctx.cookies.keySet.toList
      case "REQUEST_FILENAME" => List(path)
      case "REQUEST_LINE" => List(ctx.requestLine)
      case "REQUEST_PROTOCOL" | "RESPONSE_PROTOCOL" => List(ctx.protocol)
      case "REQUEST_URI_RAW" => List(ctx.uriRaw)
      case "REQUEST_CONTENT_TYPE" | "RESPONSE_CONTENT_TYPE" => ctx.contentType.toList
      case "RESPONSE_STATUS" => ctx.status.map(_.toString).toList
      case "REQUEST_BODY_LENGTH" | "RESPONSE_CONTENT_LENGTH" => ctx.contentLength.toList
      // case "SERVER_ADDR" => unimplementedVariable("SERVER_ADDR") // from ctx.variables
      // case "SERVER_NAME" => unimplementedVariable("SERVER_NAME") // from ctx.variables
      // case "SERVER_PORT" => unimplementedVariable("SERVER_PORT") // from ctx.variables
      case "STATUS_LINE" => List(ctx.statusLine)
      case "TIME" => List(datetime.format(DateTimeFormatter.ofPattern("HH:mm:ss")))
      case "TIME_DAY" => List(datetime.getDayOfMonth.toString)
      case "TIME_EPOCH" => List((System.currentTimeMillis / 1000).toString)
      case "TIME_HOUR" => List(datetime.getHour.toString)
      case "TIME_MIN" => List(datetime.getMinute.toString)
      case "TIME_MON" => List(datetime.getMonthValue.toString)
      case "TIME_SEC" => List(datetime.getSecond.toString)
      case "TIME_WDAY" => List(datetime.getDayOfWeek.getValue.toString)
      case "TIME_YEAR" => List(datetime.getYear.toString)
      case "UNIQUE_ID" => List(ctx.requestId)
      case "USERID" => Option(state.uidRef.get).toList
      case "FILES" => {
        ctx.body match {
          case Some(_) if ctx.isMultipartFormData => ctx.files
          case _ => List.empty
        }
      }
      case "FILES_COMBINED_SIZE" => {
        if (ctx.isMultipartFormData && ctx.files.nonEmpty) {
          ctx.contentLength.toList
        } else {
          List.empty
        }
      }
      case "FILES_NAMES" => ctx.filesNames
      case "FILES_SIZES" => List(ctx.filesNames.size.toString)
      case "FILES_TMPNAMES" => List.empty
      case "FILES_TMP_CONTENT" => List.empty
      case "REQBODY_PROCESSOR" => ctx.requestBodyProcessor
      case "MULTIPART_PART_HEADERS" => {
        ctx.body match {
          case Some(_) if ctx.isMultipartFormData => {
            val headers = ctx.multipartFormDataBody.getOrElse(Map.empty)
            key match {
              case None =>
                // Return all raw headers including malformed ones for security inspection
                headers.getOrElse("_all_headers", headers.toList.flatMap(_._2))
              case Some(h) if h.startsWith("/") && h.endsWith("/") =>
                val r = RegexPool.regex(h.substring(1, h.length - 1))
                headers.collect {
                  case (k, vs) if k != "_all_headers" && r.findFirstIn(k).isDefined => vs
                }.flatten.toList
              case Some(h) =>
                headers.collect {
                  case (k, vs) if k != "_all_headers" && k.toLowerCase == h => vs
                }.flatten.toList
            }
          }
          case _ => List.empty
        }
      }
      case "ARGS_GET" => {
        val headers = ctx.query
        key match {
          case None =>
            headers.values.flatten.toList
          case Some(h) if h.startsWith("/") && h.endsWith("/") =>
            val r = RegexPool.regex(h.substring(1, h.length - 1))
            headers.collect {
              case (k, vs) if r.findFirstIn(k).isDefined => vs
            }.flatten.toList
          case Some(h) =>
            headers.collect {
              case (k, vs) if k.toLowerCase == h => vs
            }.flatten.toList
        }
      }
      case "ARGS_GET_NAMES" => ctx.query.flatMap { case (name, values) => values.map(_ => name) }.toList
      case "ARGS_POST" => {
        ctx.body match {
          case Some(_) if ctx.isXwwwFormUrlEncoded => {
            val headers = ctx.wwwFormEncodedBody.getOrElse(Map.empty)
            key match {
              case None =>
                headers.values.flatten.toList
              case Some(h) if h.startsWith("/") && h.endsWith("/") =>
                val r = RegexPool.regex(h.substring(1, h.length - 1))
                headers.collect {
                  case (k, vs) if r.findFirstIn(k).isDefined => vs
                }.flatten.toList
              case Some(h) =>
                headers.collect {
                  case (k, vs) if k.toLowerCase == h => vs
                }.flatten.toList
            }
          }
          case _ => List.empty
        }
      }
      case "ARGS_POST_NAMES" => {
        ctx.body match {
          case Some(_) if ctx.isXwwwFormUrlEncoded => ctx.wwwFormEncodedBody.map(_.flatMap { case (name, values) => values.map(_ => name) }.toList).getOrElse(List.empty)
          case _ => List.empty
        }
      }
      case "XML" => {
        ctx.body match {
          case Some(_) if key.isDefined && ctx.isXml => ctx.xmlBody.flatMap(_.get(key.get)).getOrElse(List.empty)
          case _ => List.empty
        }
      }
      case "MATCHED_VAR" => state.txMap.get("matched_var").toList
      case "MATCHED_VARS" => state.matchedVarsLists.get("matched_vars").map(_.toList).getOrElse(List.empty)
      case "MATCHED_VAR_NAME" => state.txMap.get("matched_var_name").toList
      case "MATCHED_VARS_NAMES" => state.matchedVarsLists.get("matched_var_names").map(_.toList).getOrElse(List.empty)
      case "AUTH_TYPE" => ctx.authType.toList
      case "FULL_REQUEST" => List(ctx.fullRequest)
      case "FULL_REQUEST_LENGTH" => List(ctx.fullRequest.length.toString)
      case "MULTIPART_FILENAME" => ctx.files
      case "MULTIPART_NAME" => ctx.filesNames
      case "REQBODY_ERROR" => List.empty
      case "REQBODY_ERROR_MSG" => List.empty
      case "WEBAPPID" => state.webAppId.toList
      //////////////////////////////////////////////////////////////////////////////////////////////////////////////////
      case "HIGHEST_SEVERITY" => unimplementedVariable("HIGHEST_SEVERITY", integration) // TODO: implement it
      case "INBOUND_DATA_ERROR" => unimplementedVariable("INBOUND_DATA_ERROR", integration) // TODO: implement it
      case "MODSEC_BUILD" => unimplementedVariable("MODSEC_BUILD", integration) // TODO: implement it
      case "MSC_PCRE_LIMITS_EXCEEDED" => unimplementedVariable("MSC_PCRE_LIMITS_EXCEEDED", integration) // TODO: implement it
      case "MULTIPART_CRLF_LF_LINES" => unimplementedVariable("MULTIPART_CRLF_LF_LINES", integration) // TODO: implement it
      case "MULTIPART_STRICT_ERROR" => unimplementedVariable("MULTIPART_STRICT_ERROR", integration) // TODO: implement it
      case "MULTIPART_UNMATCHED_BOUNDARY" => unimplementedVariable("MULTIPART_UNMATCHED_BOUNDARY", integration) // TODO: implement it
      case "OUTBOUND_DATA_ERROR" => unimplementedVariable("OUTBOUND_DATA_ERROR", integration) // TODO: implement it
      case "RULE" => unimplementedVariable("RULE", integration) // TODO: implement it
      case "SESSION" => unimplementedVariable("SESSION", integration) // TODO: implement it
      case "SESSIONID" => unimplementedVariable("SESSIONID", integration) // TODO: implement it
      case "URLENCODED_ERROR" => unimplementedVariable("URLENCODED_ERROR", integration) // TODO: implement it
      //////////////////////////////////////////////////////////////////////////////////////////////////////////////////
      case "SDBM_DELETE_ERROR" => unsupportedV3Variable("SDBM_DELETE_ERROR", integration)
      case "PERF_ALL" => unsupportedV3Variable("PERF_ALL", integration)
      case "PERF_COMBINED" => unsupportedV3Variable("PERF_COMBINED", integration)
      case "PERF_GC" => unsupportedV3Variable("PERF_GC", integration)
      case "PERF_LOGGING" => unsupportedV3Variable("PERF_LOGGING", integration)
      case "PERF_PHASE1" => unsupportedV3Variable("PERF_PHASE1", integration)
      case "PERF_PHASE2" => unsupportedV3Variable("PERF_PHASE2", integration)
      case "PERF_PHASE3" => unsupportedV3Variable("PERF_PHASE3", integration)
      case "PERF_PHASE4" => unsupportedV3Variable("PERF_PHASE4", integration)
      case "PERF_PHASE5" => unsupportedV3Variable("PERF_PHASE5", integration)
      case "PERF_RULES" => unsupportedV3Variable("PERF_RULES", integration)
      case "PERF_SREAD" => unsupportedV3Variable("PERF_SREAD", integration)
      case "PERF_SWRITE" => unsupportedV3Variable("PERF_SWRITE", integration)
      case "SCRIPT_BASENAME" => unsupportedV3Variable("SCRIPT_BASENAME", integration)
      case "SCRIPT_FILENAME" => unsupportedV3Variable("SCRIPT_FILENAME", integration)
      case "SCRIPT_GID" => unsupportedV3Variable("SCRIPT_GID", integration)
      case "SCRIPT_GROUPNAME" => unsupportedV3Variable("SCRIPT_GROUPNAME", integration)
      case "SCRIPT_MODE" => unsupportedV3Variable("SCRIPT_MODE", integration)
      case "SCRIPT_UID" => unsupportedV3Variable("SCRIPT_UID", integration)
      case "SCRIPT_USERNAME" => unsupportedV3Variable("SCRIPT_USERNAME", integration)
      case "STREAM_INPUT_BODY" => unsupportedV3Variable("STREAM_INPUT_BODY", integration)
      case "STREAM_OUTPUT_BODY" => unsupportedV3Variable("STREAM_OUTPUT_BODY", integration)
      case "WEBSERVER_ERROR_LOG" => unsupportedV3Variable("WEBSERVER_ERROR_LOG", integration)
      case "USERAGENT_IP" => unsupportedV3Variable("USERAGENT_IP", integration)
      //////////////////////////////////////////////////////////////////////////////////////////////////////////////////
      case other =>
        ctx.variables.get(other)
          .orElse(ctx.variables.get(other.toLowerCase))
          .orElse(ctx.variables.get(other.toUpperCase)) match {
          case Some(v) => List(v)
          case None =>
            // fallback: unsupported collection
            integration.logDebug("unknown variable: " + other)
            Nil
        }
    }
    res
  }
}
