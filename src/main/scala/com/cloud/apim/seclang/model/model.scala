package com.cloud.apim.seclang.model

import com.cloud.apim.seclang.impl.compiler.Compiler
import com.cloud.apim.seclang.impl.parser.AntlrParser
import com.cloud.apim.seclang.impl.utils._
import com.github.blemale.scaffeine.Scaffeine
import play.api.libs.json._

import java.io.{File, InputStream}
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.net.{JarURLConnection, URI, URL}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicReference
import java.util.jar.JarFile
import java.util.{Base64, Locale}
import scala.collection.JavaConverters.{asScalaIteratorConverter, enumerationAsScalaIteratorConverter}
import scala.collection.concurrent.TrieMap
import scala.concurrent.duration.FiniteDuration
import scala.io.Source
import scala.util.matching.Regex
import scala.util.{Failure, Success, Try}

object ByteString {
  lazy val empty: ByteString = ByteString("")
}

case class ByteString(raw: String) extends AnyVal {
  def length: Int = raw.length
  def size: Int = raw.size
  def utf8String: String = raw
  def decodeBase64: ByteString = ByteString(new String(Base64.getDecoder.decode(raw), StandardCharsets.UTF_8))
}

sealed trait AstNode {
  def json: JsValue
}

final case class Configuration(
    statements: List[Statement],
    hash: String,
) extends AstNode {
  def json: JsValue = Json.obj(
    "type" -> "Configuration",
    "statements" -> JsArray(statements.map(_.json)),
    "hash" -> hash
  )
}

object Configuration {
  def empty: Configuration = Configuration(List.empty, "")
  
  val format: Format[Configuration] = new Format[Configuration] {
    def reads(json: JsValue): JsResult[Configuration] = Try {
      Configuration(
        statements = (json \ "statements").asOpt[List[JsValue]].getOrElse(List.empty).flatMap { statement =>
          Statement.format.reads(statement).asOpt
        },
        hash = (json \ "hash").asOpt[String].getOrElse("")
      )
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(config) => JsSuccess(config)
    }
    
    def writes(config: Configuration): JsValue = config.json
  }

  def fromSource(source: ConfigurationSource, includeRawRule: Boolean = false, includeComments: Boolean = false): Configuration = {
    AntlrParser.parse(source.getRules(), includeRawRule, includeComments).toOption.get
  }

  def fromList(source: ConfigurationSourceList, includeRawRule: Boolean = false, includeComments: Boolean = false): Configuration = {
    val src = source.sources.map(_.getRules()).mkString("\n")
    AntlrParser.parse(src, includeRawRule, includeComments).toOption.get
  }
}

trait FilesSource {
  def getFiles(): Map[String, String]
}
case class FilesSourceList(sources: List[FilesSource])

case class FsFilesSource(virtPath: String, path: String) extends FilesSource {
  override def getFiles(): Map[String, String] = {
    Map(virtPath -> Files.readString(new File(path).toPath))
  }
}

case class ResourceFilesSource(virtPath: String, path: String) extends FilesSource {
  override def getFiles(): Map[String, String] = {
    val resourcePath = if (path.startsWith("/")) path else "/" + path
    val stream: InputStream =
      Option(getClass.getResourceAsStream(resourcePath))
        .getOrElse(throw new IllegalArgumentException(s"Resource not found: $resourcePath"))
    val content =
      try {
        Source.fromInputStream(stream, StandardCharsets.UTF_8.name()).mkString
      } finally {
        stream.close()
      }

    Map(virtPath -> content)
  }
}

case class FsScanFilesSource(dirPath: String, pattern: String) extends FilesSource {
  private val regex: Regex = RegexPool.regex(pattern)
  override def getFiles(): Map[String, String] = {
    val root = Paths.get(dirPath)

    if (!Files.exists(root) || !Files.isDirectory(root)) {
      return Map.empty
    }

    val files: Seq[Path] =
      Files.walk(root)
        .iterator()
        .asScala
        .filter(p => Files.isRegularFile(p))
        .filter(p => regex.findFirstIn(p.getFileName.toString).isDefined)
        .toSeq
        .sortBy(_.toString)

    files
      .map { path =>
        (path.toAbsolutePath.toString.replaceFirst(dirPath, ""), Files.readString(path))
      }.toMap
  }
}

case class ResourceScanFilesSource(dirPath: String, pattern: String) extends FilesSource {

  private val regex: Regex = RegexPool.regex(pattern)

  override def getFiles(): Map[String, String] = {
    val normalizedPath =
      if (dirPath.startsWith("/")) dirPath.drop(1) else dirPath

    val url: URL =
      Option(getClass.getClassLoader.getResource(normalizedPath))
        .getOrElse(return Map.empty)

    url.getProtocol match {
      case "file" => scanFileSystem(url)
      case "jar"  => scanJar(url)
      case _      => Map.empty
    }
  }

  private def scanFileSystem(url: URL): Map[String, String] = {
    val root = Paths.get(url.toURI)

    Files.walk(root).iterator().asScala
      .filter(Files.isRegularFile(_))
      .filter(p => regex.findFirstIn(p.getFileName.toString).isDefined)
      .toSeq
      .sortBy(_.toString)
      .map { path =>
        val virtPath =
          "/" + root.relativize(path).toString.replace("\\", "/")

        virtPath -> Files.readString(path, StandardCharsets.UTF_8)
      }.toMap
  }

  private def scanJar(url: URL): Map[String, String] = {
    val conn = url.openConnection().asInstanceOf[JarURLConnection]
    val jar: JarFile = conn.getJarFile
    val rootEntry = conn.getEntryName

    jar.entries()
      .asScala
      .filter(e => !e.isDirectory)
      .filter(_.getName.startsWith(rootEntry))
      .filter(e => regex.findFirstIn(e.getName.split("/").last).isDefined)
      .toSeq
      .sortBy(_.getName)
      .map { entry =>
        val is: InputStream = jar.getInputStream(entry)
        val content =
          try {
            Source.fromInputStream(is, StandardCharsets.UTF_8.name()).mkString
          } finally {
            is.close()
          }

        val virtPath = "/" + entry.getName.stripPrefix(rootEntry).stripPrefix("/")

        virtPath -> content
      }.toMap
  }
}

object HttpFilesSource {
  val client = HttpClient.newHttpClient()
}

case class HttpFilesSource(virtPath: String, url: String) extends FilesSource {
  override def getFiles(): Map[String, String] = {
    val request = HttpRequest.newBuilder()
      .uri(URI.create(url))
      .GET()
      .build()
    val response = HttpConfigurationSource.client.send(
      request,
      HttpResponse.BodyHandlers.ofString()
    )
    Map(virtPath -> response.body())
  }
}

case class RawFilesSource(virtPath: String, content: String) extends FilesSource {
  override def getFiles(): Map[String, String] = Map(virtPath -> content)
}

case class RawFsFilesSource(files: Map[String, String]) extends FilesSource {
  override def getFiles(): Map[String, String] = files
}


object ConfigurationSourceList {
  val empty: ConfigurationSourceList = ConfigurationSourceList(List.empty)
}

case class ConfigurationSourceList(sources: List[ConfigurationSource])

trait ConfigurationSource {
  def getRules(): String
  def asList(): ConfigurationSourceList = ConfigurationSourceList(List(this))
}

case class FileConfigurationSource(path: String) extends ConfigurationSource {
  def getRules(): String = {
    Files.readString(new File(path).toPath)
  }
}

case class ResourceConfigurationSource(path: String) extends ConfigurationSource {
  def getRules(): String = {
    val stream: InputStream =
      Option(getClass.getResourceAsStream(path))
        .getOrElse(throw new IllegalArgumentException(s"Resource not found: $path"))
    try {
      Source.fromInputStream(stream, StandardCharsets.UTF_8.name()).mkString
    } finally {
      stream.close()
    }
  }
}


case class FileScanConfigurationSource(dirPath: String, pattern: String) extends ConfigurationSource {
  private val regex: Regex = RegexPool.regex(pattern)
  def getRules(): String = {
    val root = Paths.get(dirPath)

    if (!Files.exists(root) || !Files.isDirectory(root)) {
      return ""
    }

    val files: Seq[Path] =
      Files.walk(root)
        .iterator()
        .asScala
        .filter(p => Files.isRegularFile(p))
        .filter(p => regex.findFirstIn(p.getFileName.toString).isDefined)
        .toSeq
        .sortBy(_.toString)

    files
      .map { path =>
        Files.readString(path)
      }
      .mkString("\n")
  }
}

case class ResourceScanConfigurationSource(dirPath: String, pattern: String)
  extends ConfigurationSource {

  private val regex: Regex = RegexPool.regex(pattern)

  override def getRules(): String = {
    val normalizedPath =
      if (dirPath.startsWith("/")) dirPath.drop(1) else dirPath
    val url: URL =
      Option(getClass.getClassLoader.getResource(normalizedPath))
        .getOrElse(return "")
    url.getProtocol match {
      case "file" => scanFileSystem(url)
      case "jar"  => scanJar(url)
      case _      => ""
    }
  }

  private def scanFileSystem(url: URL): String = {
    val root = Paths.get(url.toURI)
    Files.walk(root).iterator().asScala
      .filter(Files.isRegularFile(_))
      .filter(p => regex.findFirstIn(p.getFileName.toString).isDefined)
      .toSeq
      .sortBy(_.toString)
      .map(p => Files.readString(p, StandardCharsets.UTF_8))
      .mkString("\n")
  }

  private def scanJar(url: URL): String = {
    val conn = url.openConnection().asInstanceOf[JarURLConnection]
    val jar: JarFile = conn.getJarFile
    val rootEntry = conn.getEntryName
    jar.entries().asScala
      .filter(e => !e.isDirectory)
      .filter(_.getName.startsWith(rootEntry))
      .filter(e => regex.findFirstIn(e.getName.split("/").last).isDefined)
      .toSeq
      .sortBy(_.getName)
      .map { entry =>
        val is: InputStream = jar.getInputStream(entry)
        try {
          Source.fromInputStream(is, StandardCharsets.UTF_8.name()).mkString
        } finally {
          is.close()
        }
      }
      .mkString("\n")
  }
}

object HttpConfigurationSource {
  val client = HttpClient.newHttpClient()
}

case class HttpConfigurationSource(url: String) extends ConfigurationSource {
  override def getRules(): String = {
    val request = HttpRequest.newBuilder()
      .uri(URI.create(url))
      .GET()
      .build()
    val response = HttpConfigurationSource.client.send(
      request,
      HttpResponse.BodyHandlers.ofString()
    )
    response.body()
  }
}

case class RawConfigurationSource(rules: String) extends ConfigurationSource {
  override def getRules(): String = rules
}


sealed trait Statement extends AstNode

object Statement {
  val format = new Format[Statement] {
    override def reads(json: JsValue): JsResult[Statement] = Try {
      val typ = (json \ "type").as[String]
      typ match {
        case "SecRule" => SecRule.format.reads(json).get
        case "SecRuleScript" => SecRuleScript.format.reads(json).get
        case "SecAction" => SecAction.format.reads(json).get
        case "SecRuleRemoveById" => SecRuleRemoveById.format.reads(json).get
        case "SecRuleRemoveByMsg" => SecRuleRemoveByMsg.format.reads(json).get
        case "SecRuleRemoveByTag" => SecRuleRemoveByTag.format.reads(json).get
        case "SecRuleUpdateActionById" => SecRuleUpdateActionById.format.reads(json).get
        case "SecMarker" => SecMarker.format.reads(json).get
        case "EngineConfigDirective" => EngineConfigDirective.format.reads(json).get
        case other => throw new RuntimeException(s"Unknown statement type: $other")
      }
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(statement) => JsSuccess(statement)
    }

    override def writes(o: Statement): JsValue = o.json
  }
}

object SecRule {
  val format: Format[SecRule] = new Format[SecRule] {
    def reads(json: JsValue): JsResult[SecRule] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val variables = Variables.format.reads((json \ "variables").as[JsObject]).get
      val operator = Operator.format.reads((json \ "operator").as[JsObject]).get
      val actions = (json \ "actions").asOpt[JsObject].flatMap(Actions.format.reads(_).asOpt)
      val raw = (json \ "raw").asOpt[String].getOrElse("")
      SecRule(commentBlock, variables, operator, actions, raw)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(rule) => JsSuccess(rule)
    }
    def writes(rule: SecRule): JsValue = rule.json
  }
}

final case class SecRule(
    commentBlock: Option[CommentBlock],
    variables: Variables,
    operator: Operator,
    actions: Option[Actions],
    raw: String,
) extends Statement {

  def noComments(): SecRule = copy(commentBlock = None)

  lazy val id: Option[Int] = actions.flatMap(_.actions.collectFirst {
    case Action.Id(v) => v
  })
  
  lazy val phase: Int = actions.flatMap(_.actions.collectFirst {
    case Action.Phase(p) => p
  }).getOrElse(2)
  
  lazy val isChain: Boolean = actions.exists(_.actions.exists(_ == Action.Chain))

  lazy val tags: Set[String] = actions.toList.flatMap(_.actions.collect {
    case Action.Tag(v) => v
  }).toSet

  lazy val msgs: Set[String] = actions.toList.flatMap(_.actions.collect {
    case Action.Msg(v) => v
  }).toSet

  def json: JsValue = Json.obj(
    "type" -> "SecRule",
    "id" -> id.map(v => JsNumber(BigDecimal.valueOf(v))).getOrElse(JsNull).as[JsValue],
    "phase" -> phase,
    "chain" -> isChain,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
    "variables" -> variables.json,
    "operator" -> operator.json,
    "actions" -> actions.map(_.json).getOrElse(JsNull).as[JsValue],
    "raw" -> raw,
  )
}

object SecRuleScript {
  val format: Format[SecRuleScript] = new Format[SecRuleScript] {
    def reads(json: JsValue): JsResult[SecRuleScript] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val filePath = (json \ "file_path").as[String]
      val actions = (json \ "actions").asOpt[JsObject].flatMap(Actions.format.reads(_).asOpt)
      SecRuleScript(commentBlock, filePath, actions)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(script) => JsSuccess(script)
    }
    def writes(script: SecRuleScript): JsValue = script.json
  }
}

final case class SecRuleScript(
    commentBlock: Option[CommentBlock],
    filePath: String,
    actions: Option[Actions]
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecRuleScript",
    "file_path" -> filePath,
    "actions" -> actions.map(_.json).getOrElse(JsNull).as[JsValue],
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

object SecAction {
  val format: Format[SecAction] = new Format[SecAction] {
    def reads(json: JsValue): JsResult[SecAction] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val actions = Actions.format.reads((json \ "actions").as[JsObject]).get
      val raw = (json \ "raw").asOpt[String].getOrElse("")
      SecAction(commentBlock, actions, raw)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(action) => JsSuccess(action)
    }
    def writes(action: SecAction): JsValue = action.json
  }
}

final case class SecAction(
    commentBlock: Option[CommentBlock],
    actions: Actions,
    raw: String,
) extends Statement {
  lazy val id: Option[Int] = actions.actions.collectFirst {
    case Action.Id(v) => v
  }
  lazy val phase: Int = actions.actions.collectFirst {
    case Action.Phase(p) => p
  }.getOrElse(2)
  lazy val tags: Set[String] = actions.actions.collect {
    case Action.Tag(v) => v
  }.toSet
  lazy val msgs: Set[String] = actions.actions.collect {
    case Action.Msg(v) => v
  }.toSet
  def json: JsValue = Json.obj(
    "type" -> "SecAction",
    "id" -> id,
    "phase" -> phase,
    "actions" -> actions.json,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
    "raw" -> raw,
  )
}

object SecRuleRemoveById {
  val format: Format[SecRuleRemoveById] = new Format[SecRuleRemoveById] {
    def reads(json: JsValue): JsResult[SecRuleRemoveById] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val ids = (json \ "ids").as[List[Int]]
      SecRuleRemoveById(commentBlock, ids)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(remove) => JsSuccess(remove)
    }
    def writes(remove: SecRuleRemoveById): JsValue = remove.json
  }
}

final case class SecRuleRemoveById(
    commentBlock: Option[CommentBlock],
    ids: List[Int]
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecRuleRemoveById",
    "ids" -> JsArray(ids.map(id => JsNumber(BigDecimal.valueOf(id)))),
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

object SecRuleRemoveByMsg {
  val format: Format[SecRuleRemoveByMsg] = new Format[SecRuleRemoveByMsg] {
    def reads(json: JsValue): JsResult[SecRuleRemoveByMsg] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val value = (json \ "value").as[String]
      SecRuleRemoveByMsg(commentBlock, value)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(remove) => JsSuccess(remove)
    }
    def writes(remove: SecRuleRemoveByMsg): JsValue = remove.json
  }
}

final case class SecRuleRemoveByMsg(
    commentBlock: Option[CommentBlock],
    value: String
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecRuleRemoveByMsg",
    "value" -> value,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

object SecRuleRemoveByTag {
  val format: Format[SecRuleRemoveByTag] = new Format[SecRuleRemoveByTag] {
    def reads(json: JsValue): JsResult[SecRuleRemoveByTag] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val value = (json \ "value").as[String]
      SecRuleRemoveByTag(commentBlock, value)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(remove) => JsSuccess(remove)
    }
    def writes(remove: SecRuleRemoveByTag): JsValue = remove.json
  }
}

final case class SecRuleRemoveByTag(
    commentBlock: Option[CommentBlock],
    value: String
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecRuleRemoveByTag",
    "value" -> value,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

final case class SecRuleUpdateTargetById(
    commentBlock: Option[CommentBlock],
    id: Int,
    variables: UpdateVariables,
    negatedVariables: UpdateVariables,
) extends Statement {
  def json: JsValue = Json.obj(
    "id" -> id,
    "variables" -> variables.json,
    "negated_variables" -> negatedVariables.json,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

final case class SecRuleUpdateTargetByMsg(
    commentBlock: Option[CommentBlock],
    value: String,
    variables: UpdateVariables,
    negatedVariables: UpdateVariables,
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecRuleUpdateTargetByMsg",
    "value" -> value,
    "variables" -> variables.json,
    "negated_variables" -> negatedVariables.json,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

final case class SecRuleUpdateTargetByTag(
    commentBlock: Option[CommentBlock],
    value: String,
    variables: UpdateVariables,
    negatedVariables: UpdateVariables,
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecRuleUpdateTargetByTag",
    "value" -> value,
    "variables" -> variables.json,
    "negated_variables" -> negatedVariables.json,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

object SecRuleUpdateActionById {
  val format: Format[SecRuleUpdateActionById] = new Format[SecRuleUpdateActionById] {
    def reads(json: JsValue): JsResult[SecRuleUpdateActionById] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val id = (json \ "id").as[Int]
      val actions = Actions.format.reads((json \ "actions").as[JsObject]).get
      SecRuleUpdateActionById(commentBlock, id, actions)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(update) => JsSuccess(update)
    }
    def writes(update: SecRuleUpdateActionById): JsValue = update.json
  }
}

final case class SecRuleUpdateActionById(
    commentBlock: Option[CommentBlock],
    id: Int,
    actions: Actions
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecRuleUpdateActionById",
    "id" -> id,
    "actions" -> actions.json,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

object SecMarker {
  val format: Format[SecMarker] = new Format[SecMarker] {
    def reads(json: JsValue): JsResult[SecMarker] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val name = (json \ "name").as[String]
      SecMarker(commentBlock, name)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(marker) => JsSuccess(marker)
    }
    def writes(marker: SecMarker): JsValue = marker.json
  }
}

final case class SecMarker(
    commentBlock: Option[CommentBlock],
    name: String
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "SecMarker",
    "name" -> name,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

object EngineConfigDirective {
  val format: Format[EngineConfigDirective] = new Format[EngineConfigDirective] {
    def reads(json: JsValue): JsResult[EngineConfigDirective] = Try {
      val commentBlock = (json \ "comment_block").asOpt[JsObject].flatMap(CommentBlock.format.reads(_).asOpt)
      val directive = ConfigDirective.format.reads((json \ "directive").as[JsObject]).get
      EngineConfigDirective(commentBlock, directive)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(config) => JsSuccess(config)
    }
    def writes(config: EngineConfigDirective): JsValue = config.json
  }
}

final case class EngineConfigDirective(
    commentBlock: Option[CommentBlock],
    directive: ConfigDirective
) extends Statement {
  def json: JsValue = Json.obj(
    "type" -> "EngineConfigDirective",
    "directive" -> directive.json,
    "comment_block" -> commentBlock.map(_.json).getOrElse(JsNull).as[JsValue],
  )
}

object CommentBlock {
  val format: Format[CommentBlock] = new Format[CommentBlock] {
    def reads(json: JsValue): JsResult[CommentBlock] = Try {
      val comments = (json \ "comments").as[List[JsValue]].flatMap { c =>
        Comment.format.reads(c).asOpt
      }
      CommentBlock(comments)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(block) => JsSuccess(block)
    }
    def writes(block: CommentBlock): JsValue = block.json
  }
}

final case class CommentBlock(
    comments: List[Comment]
) extends AstNode {
  def json: JsValue = Json.obj(
    "type" -> "CommentBlock",
    "comments" -> JsArray(comments.map(_.json))
  )
}

object Comment {
  val format: Format[Comment] = new Format[Comment] {
    def reads(json: JsValue): JsResult[Comment] = Try {
      val text = (json \ "text").as[String]
      Comment(text)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(comment) => JsSuccess(comment)
    }
    def writes(comment: Comment): JsValue = comment.json
  }
}

final case class Comment(
    text: String
) extends AstNode {
  def json: JsValue = Json.obj(
    "type" -> "Comment",
    "text" -> text
  )
}

sealed trait ConfigDirective extends AstNode {
  def json: JsValue
}

object ConfigDirective {
  val format: Format[ConfigDirective] = new Format[ConfigDirective] {
    def reads(json: JsValue): JsResult[ConfigDirective] = Try {
      val typ = (json \ "type").as[String]
      typ match {
        case "AuditLog" => AuditLog((json \ "value").as[String])
        case "AuditEngine" => AuditEngine((json \ "value").as[String])
        case "AuditLogParts" => AuditLogParts((json \ "parts").as[List[String]])
        case "ComponentSignature" => ComponentSignature((json \ "value").as[String])
        case "ServerSignature" => ServerSignature((json \ "value").as[String])
        case "WebAppId" => WebAppId((json \ "value").as[String])
        case "CacheTransformations" => CacheTransformations((json \ "options").as[List[JsValue]].flatMap(ConfigOption.format.reads(_).asOpt))
        case "ChrootDir" => ChrootDir((json \ "value").as[String])
        case "ConnEngine" => ConnEngine((json \ "value").as[String])
        case "ArgumentSeparator" => ArgumentSeparator((json \ "value").as[String])
        case "DebugLog" => DebugLog((json \ "value").as[String])
        case "DebugLogLevel" => DebugLogLevel((json \ "value").as[Int])
        case "GeoLookupDb" => GeoLookupDb((json \ "value").as[String])
        case "HttpBlKey" => HttpBlKey((json \ "value").as[String])
        case "RuleEngine" => RuleEngine((json \ "value").as[String])
        case "RequestBodyAccess" => RequestBodyAccess((json \ "value").as[String])
        case "RequestBodyLimit" => RequestBodyLimit((json \ "value").as[Int])
        case "ResponseBodyAccess" => ResponseBodyAccess((json \ "value").as[String])
        case "ResponseBodyLimit" => ResponseBodyLimit((json \ "value").as[Int])
        case "DefaultAction" => DefaultAction(Actions.format.reads((json \ "actions").as[JsObject]).get)
        case "CollectionTimeout" => CollectionTimeout((json \ "value").as[Int])
        case "Include" => Include((json \ "path").as[String])
        case "DataDir" => DataDir((json \ "value").as[String])
        case "TmpDir" => TmpDir((json \ "value").as[String])
        case "Raw" => Raw((json \ "name").as[String], (json \ "value").as[String])
        case other => throw new RuntimeException(s"Unknown ConfigDirective type: $other")
      }
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(directive) => JsSuccess(directive)
    }
    def writes(directive: ConfigDirective): JsValue = directive.json
  }

  final case class AuditLog(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "AuditLog", "value" -> value)
  }
  final case class AuditEngine(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "AuditEngine", "value" -> value)
  }
  final case class AuditLogParts(parts: List[String]) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "AuditLogParts", "parts" -> parts)
  }
  final case class ComponentSignature(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "ComponentSignature", "value" -> value)
  }
  final case class ServerSignature(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "ServerSignature", "value" -> value)
  }
  final case class WebAppId(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "WebAppId", "value" -> value)
  }
  final case class CacheTransformations(options: List[ConfigOption]) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "CacheTransformations", "options" -> options.map(_.json))
  }
  final case class ChrootDir(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "ChrootDir", "value" -> value)
  }
  final case class ConnEngine(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "ConnEngine", "value" -> value)
  }
  final case class ArgumentSeparator(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "ArgumentSeparator", "value" -> value)
  }
  final case class DebugLog(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "DebugLog", "value" -> value)
  }
  final case class DebugLogLevel(value: Int) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "DebugLogLevel", "value" -> value)
  }
  final case class GeoLookupDb(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "GeoLookupDb", "value" -> value)
  }
  final case class HttpBlKey(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "HttpBlKey", "value" -> value)
  }
  final case class RuleEngine(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "RuleEngine", "value" -> value)
  }
  final case class RequestBodyAccess(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "RequestBodyAccess", "value" -> value)
  }
  final case class RequestBodyLimit(value: Int) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "RequestBodyLimit", "value" -> value)
  }
  final case class ResponseBodyAccess(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "ResponseBodyAccess", "value" -> value)
  }
  final case class ResponseBodyLimit(value: Int) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "ResponseBodyLimit", "value" -> value)
  }
  final case class DefaultAction(actions: Actions) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "DefaultAction", "actions" -> actions.json)
  }
  final case class CollectionTimeout(value: Int) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "CollectionTimeout", "value" -> value)
  }
  final case class Include(path: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "Include", "path" -> path)
  }
  final case class DataDir(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "DataDir", "value" -> value)
  }
  final case class TmpDir(value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "TmpDir", "value" -> value)
  }
  final case class Raw(name: String, value: String) extends ConfigDirective {
    def json: JsValue = Json.obj("type" -> "Raw", "name" -> name, "value" -> value)
  }
}

object ConfigOption {
  val format: Format[ConfigOption] = new Format[ConfigOption] {
    def reads(json: JsValue): JsResult[ConfigOption] = Try {
      val name = (json \ "name").as[String]
      val value = (json \ "value").asOpt[String]
      ConfigOption(name, value)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(option) => JsSuccess(option)
    }
    def writes(option: ConfigOption): JsValue = option.json
  }
}

final case class ConfigOption(
    name: String,
    value: Option[String]
) extends AstNode {
  def json: JsValue = Json.obj("type" -> "ConfigOption", "name" -> name, "value" -> value)
}

object Variables {
  val format: Format[Variables] = new Format[Variables] {
    def reads(json: JsValue): JsResult[Variables] = Try {
      val negated = (json \ "negated").as[Boolean]
      val count = (json \ "count").as[Boolean]
      val variables = (json \ "variables").as[List[JsValue]].flatMap(Variable.format.reads(_).asOpt)
      val negated_variables = (json \ "negated_variables").as[List[JsValue]].flatMap(Variable.format.reads(_).asOpt)
      Variables(negated, count, variables, negated_variables)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(vars) => JsSuccess(vars)
    }
    def writes(vars: Variables): JsValue = vars.json
  }
}

final case class Variables(
    negated: Boolean,
    count: Boolean,
    variables: List[Variable],
    negatedVariables: List[Variable]
) extends AstNode {
  def json: JsValue = Json.obj(
    "type" -> "Variables",
    "negated" -> negated,
    "count" -> count,
    "variables" -> JsArray(variables.map(_.json)),
    "negated_variables" -> JsArray(negatedVariables.map(_.json)),
  )
}

object UpdateVariables {
  val format: Format[UpdateVariables] = new Format[UpdateVariables] {
    def reads(json: JsValue): JsResult[UpdateVariables] = Try {
      val negated = (json \ "negated").as[Boolean]
      val count = (json \ "count").as[Boolean]
      val variables = (json \ "variables").as[List[JsValue]].flatMap(Variable.format.reads(_).asOpt)
      UpdateVariables(negated, count, variables)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(vars) => JsSuccess(vars)
    }
    def writes(vars: UpdateVariables): JsValue = vars.json
  }
}

final case class UpdateVariables(
    negated: Boolean,
    count: Boolean,
    variables: List[Variable]
) extends AstNode {
  def json: JsValue = Json.obj(
    "type" -> "UpdateVariables",
    "negated" -> negated,
    "count" -> count,
    "variables" -> JsArray(variables.map(_.json))
  )
}

sealed trait Variable extends AstNode

object Variable {
  val format: Format[Variable] = new Format[Variable] {
    def reads(json: JsValue): JsResult[Variable] = Try {
      val typ = (json \ "type").as[String]
      typ match {
        case "SimpleVariable" => Simple((json \ "name").as[String])
        case "CollectionVariable" => Collection(
          (json \ "collection").as[String],
          (json \ "key").asOpt[String]
        )
        case other => throw new RuntimeException(s"Unknown Variable type: $other")
      }
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(variable) => JsSuccess(variable)
    }
    def writes(variable: Variable): JsValue = variable.json
  }

  final case class Simple(name: String) extends Variable {
    def json: JsValue = Json.obj("type" -> "SimpleVariable", "name" -> name)
  }
  final case class Collection(collection: String, key: Option[String]) extends Variable {
    def json: JsValue = Json.obj("type" -> "CollectionVariable", "collection" -> collection, "key" -> key)
    override def toString: String = key match {
      case None => collection
      case Some(k) => s"$collection:$k"
    }
  }
}

sealed trait Operator extends AstNode

object Operator {
  val format: Format[Operator] = new Format[Operator] {
    def reads(json: JsValue): JsResult[Operator] = Try {
      val operatorType = (json \ "operator_type").as[String]
      operatorType match {
        case "negated" => Negated(format.reads((json \ "operator").as[JsObject]).get)
        case "begins_with" => BeginsWith((json \ "value").as[String])
        case "contains" => Contains((json \ "value").as[String])
        case "contains_word" => ContainsWord((json \ "value").as[String])
        case "detect_sqli" => DetectSQLi((json \ "value").as[String])
        case "detect_xss" => DetectXSS((json \ "value").as[String])
        case "ends_with" => EndsWith((json \ "value").as[String])
        case "eq" => Eq((json \ "value").as[String])
        case "fuzzy_hash" => FuzzyHash((json \ "value").as[String])
        case "ge" => Ge((json \ "value").as[String])
        case "geo_lookup" => GeoLookup((json \ "value").as[String])
        case "gsb_lookup" => GsbLookup((json \ "value").as[String])
        case "gt" => Gt((json \ "value").as[String])
        case "inspect_file" => InspectFile((json \ "value").as[String])
        case "ip_match" => IpMatch((json \ "value").as[String])
        case "ip_match_from_file" => IpMatchFromFile((json \ "value").as[String])
        case "le" => Le((json \ "value").as[String])
        case "lt" => Lt((json \ "value").as[String])
        case "pm" => Pm((json \ "value").as[String])
        case "pm_from_file" => PmFromFile((json \ "value").as[String])
        case "rbl" => Rbl((json \ "value").as[String])
        case "rsub" => Rsub((json \ "value").as[String])
        case "rx" => Rx((json \ "pattern").as[String])
        case "rx_global" => RxGlobal((json \ "pattern").as[String])
        case "streq" => Streq((json \ "value").as[String])
        case "strmatch" => StrMatch((json \ "value").as[String])
        case "unconditional_match" => UnconditionalMatch()
        case "validate_byte_range" => ValidateByteRange((json \ "value").as[String])
        case "validate_dtd" => ValidateDTD((json \ "value").as[String])
        case "validate_hash" => ValidateHash((json \ "value").as[String])
        case "validate_schema" => ValidateSchema((json \ "value").as[String])
        case "validate_url_encoding" => ValidateUrlEncoding((json \ "value").as[String])
        case "validate_utf8_encoding" => ValidateUtf8Encoding((json \ "value").as[String])
        case "verify_cc" => VerifyCC((json \ "value").as[String])
        case "verify_cpf" => VerifyCPF((json \ "value").as[String])
        case "verify_ssn" => VerifySSN((json \ "value").as[String])
        case "verify_svnr" => VerifySVNR((json \ "value").as[String])
        case "within" => Within((json \ "value").as[String])
        case "raw" => Raw((json \ "name").as[String], (json \ "value").as[String])
        case other => throw new RuntimeException(s"Unknown Operator type: $other")
      }
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(operator) => JsSuccess(operator)
    }
    def writes(operator: Operator): JsValue = operator.json
  }
  
  final case class Negated(operator: Operator) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "negated", "operator" -> operator.json)
  }
  
  final case class BeginsWith(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "begins_with", "value" -> value)
  }
  final case class Contains(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "contains", "value" -> value)
  }
  final case class ContainsWord(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "contains_word", "value" -> value)
  }
  final case class DetectSQLi(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "detect_sqli", "value" -> value)
  }
  final case class DetectXSS(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "detect_xss", "value" -> value)
  }
  final case class EndsWith(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "ends_with", "value" -> value)
  }
  final case class Eq(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "eq", "value" -> value)
  }
  final case class FuzzyHash(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "fuzzy_hash", "value" -> value)
  }
  final case class Ge(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "ge", "value" -> value)
  }
  final case class GeoLookup(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "geo_lookup", "value" -> value)
  }
  final case class GsbLookup(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "gsb_lookup", "value" -> value)
  }
  final case class Gt(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "gt", "value" -> value)
  }
  final case class InspectFile(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "inspect_file", "value" -> value)
  }
  final case class IpMatch(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "ip_match", "value" -> value)
  }
  final case class IpMatchFromFile(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "ip_match_from_file", "value" -> value)
  }
  final case class Le(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "le", "value" -> value)
  }
  final case class Lt(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "lt", "value" -> value)
  }
  final case class NoMatch() extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "no_match")
  }
  final case class Pm(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "pm", "value" -> value)
  }
  final case class PmFromFile(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "pm_from_file", "value" -> value)
  }
  final case class Rbl(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "rbl", "value" -> value)
  }
  final case class Rsub(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "rsub", "value" -> value)
  }
  final case class Rx(pattern: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "rx", "pattern" -> pattern)
  }
  final case class RxGlobal(pattern: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "rx_global", "pattern" -> pattern)
  }
  final case class Streq(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "streq", "value" -> value)
  }
  final case class StrMatch(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "strmatch", "value" -> value)
  }
  final case class UnconditionalMatch() extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "unconditional_match")
  }
  final case class ValidateByteRange(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "validate_byte_range", "value" -> value)
  }
  final case class ValidateDTD(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "validate_dtd", "value" -> value)
  }
  final case class ValidateHash(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "validate_hash", "value" -> value)
  }
  final case class ValidateSchema(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "validate_schema", "value" -> value)
  }
  final case class ValidateUrlEncoding(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "validate_url_encoding", "value" -> value)
  }
  final case class ValidateUtf8Encoding(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "validate_utf8_encoding", "value" -> value)
  }
  final case class VerifyCC(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "verify_cc", "value" -> value)
  }
  final case class VerifyCPF(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "verify_cpf", "value" -> value)
  }
  final case class VerifySSN(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "verify_ssn", "value" -> value)
  }
  final case class VerifySVNR(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "verify_svnr", "value" -> value)
  }
  final case class Within(value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "within", "value" -> value)
  }
  final case class Raw(name: String, value: String) extends Operator {
    def json: JsValue = Json.obj("type" -> "Operator", "operator_type" -> "raw", "name" -> name, "value" -> value)
  }
}

object Actions {
  val format: Format[Actions] = new Format[Actions] {
    def reads(json: JsValue): JsResult[Actions] = Try {
      val actions = (json \ "actions").as[List[JsValue]].flatMap(Action.format.reads(_).asOpt)
      Actions(actions)
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(actions) => JsSuccess(actions)
    }
    def writes(actions: Actions): JsValue = actions.json
  }
}

final case class Actions(
    actions: List[Action]
) extends AstNode {
  def json: JsValue = Json.obj("type" -> "Actions", "actions" -> actions.map(_.json))
  lazy val hasPhase: Boolean = phase.isDefined
  lazy val phase: Option[Int] = actions.collectFirst {
    case Action.Phase(p) => p
  }
}

sealed trait Action extends AstNode {
  def json: JsValue
  def isMetaData: Boolean = false
  def isData: Boolean = false
  def isDisruptive: Boolean = false
  def isNonDisruptive: Boolean = false
  def isFlow: Boolean = false
  def needsRun: Boolean = false
  def isCtl: Boolean = false
}
sealed trait DataAction extends Action {
  override def isData: Boolean = true
}
sealed trait NonDisruptiveAction extends Action {
  override def isNonDisruptive: Boolean = true
}
sealed trait MetaDataAction extends Action {
  override def isMetaData: Boolean = true
}
sealed trait FlowAction extends Action {
  override def isFlow: Boolean = true
}
sealed trait DisruptiveAction extends Action {
  override def isDisruptive: Boolean = true
}
sealed trait NeedRunAction extends Action {
  override def needsRun: Boolean = true
}
sealed trait UnsupportedAction extends Action

object Action {
  val format: Format[Action] = new Format[Action] {
    def reads(json: JsValue): JsResult[Action] = Try {
      val typ = (json \ "type").as[String]
      val actionType = (json \ "action_type").as[String]
      
      (typ, actionType) match {
        case ("Action", "accuracy") => Accuracy((json \ "value").as[Int])
        case ("Action", "allow") => Allow((json \ "value").as[String])
        case ("Action", "append") => Append((json \ "value").as[String])
        case ("Action", "audit_log") => AuditLog()
        case ("Action", "block") => Block()
        case ("Action", "capture") => Capture()
        case ("Action", "chain") => Chain
        case ("Action", "deny") => Deny
        case ("Action", "deprecate_var") => DeprecateVar((json \ "expr").as[String])
        case ("Action", "drop") => Drop
        case ("Action", "exec") => Exec((json \ "value").as[String])
        case ("Action", "expire_var") => ExpireVar((json \ "expr").as[String])
        case ("Action", "id") => Id((json \ "value").as[Int])
        case ("Action", "init_col") => InitCol((json \ "value").as[String])
        case ("Action", "log_data") => LogData((json \ "value").as[String])
        case ("Action", "log") => Log
        case ("Action", "maturity") => Maturity((json \ "value").as[Int])
        case ("Action", "msg") => Msg((json \ "value").as[String])
        case ("Action", "multi_match") => MultiMatch
        case ("Action", "no_audit_log") => NoAuditLog
        case ("Action", "no_log") => NoLog
        case ("Action", "pass") => Pass
        case ("Action", "pause") => Pause((json \ "value").as[Int])
        case ("Action", "phase") => Phase((json \ "value").as[Int])
        case ("Action", "prepend") => Prepend((json \ "value").as[String])
        case ("Action", "proxy") => Proxy((json \ "value").as[String])
        case ("Action", "redirect") => Redirect((json \ "value").as[String])
        case ("Action", "rev") => Rev((json \ "value").as[String])
        case ("Action", "sanitise_arg") => SanitiseArg((json \ "value").as[String])
        case ("Action", "sanitise_matched_bytes") => SanitiseMatchedBytes((json \ "value").as[String])
        case ("Action", "sanitise_matched") => SanitiseMatched()
        case ("Action", "sanitise_request_header") => SanitiseRequestHeader((json \ "value").as[String])
        case ("Action", "sanitise_response_header") => SanitiseResponseHeader((json \ "value").as[String])
        case ("Action", "set_env") => SetEnv((json \ "value").as[String])
        case ("Action", "set_rsc") => SetRsc((json \ "value").as[String])
        case ("Action", "set_sid") => SetSid((json \ "value").as[String])
        case ("Action", "set_uid") => SetUid((json \ "value").as[String])
        case ("Action", "set_var") => SetVar((json \ "expr").as[String])
        case ("Action", "severity") => Severity(SeverityValue((json \ "value").as[String]))
        case ("Action", "skip_after") => SkipAfter((json \ "marker").as[String])
        case ("Action", "skip") => Skip((json \ "count").as[Int])
        case ("Action", "status") => Status((json \ "code").as[Int])
        case ("Action", "tag") => Tag((json \ "value").as[String])
        case ("Action", "ver") => Ver((json \ "value").as[String])
        case ("Action", "xmlns") => Xmlns((json \ "value").as[String])
        case ("Action", "transform") => Transform((json \ "name").as[String])
        case ("Action", "raw") => Raw((json \ "name").as[String], (json \ "value").asOpt[String])
        case ("CtlAction", "audit_engine") => CtlAction.AuditEngine((json \ "value").as[String])
        case ("CtlAction", "audit_log_parts") => CtlAction.AuditLogParts((json \ "parts").as[String])
        case ("CtlAction", "request_body_processor") => CtlAction.RequestBodyProcessor((json \ "value").as[String])
        case ("CtlAction", "force_request_body_variable") => CtlAction.ForceRequestBodyVariable((json \ "value").as[String])
        case ("CtlAction", "request_body_access") => CtlAction.RequestBodyAccess((json \ "value").as[String])
        case ("CtlAction", "rule_engine") => CtlAction.RuleEngine((json \ "value").as[String])
        case ("CtlAction", "rule_remove_by_tag") => CtlAction.RuleRemoveByTag((json \ "tag").as[String])
        case ("CtlAction", "rule_remove_by_id") => CtlAction.RuleRemoveById((json \ "id").as[Int])
        case ("CtlAction", "rule_remove_target_by_id") => CtlAction.RuleRemoveTargetById((json \ "id").as[Int], (json \ "target").as[String])
        case ("CtlAction", "rule_remove_target_by_tag") => CtlAction.RuleRemoveTargetByTag((json \ "tag").as[String], (json \ "target").as[String])
        case other => throw new RuntimeException(s"Unknown Action type: $other")
      }
    } match {
      case Failure(ex) => 
        ex.printStackTrace()
        JsError(ex.getMessage)
      case Success(action) => JsSuccess(action)
    }
    def writes(action: Action): JsValue = action.json
  }
  
  final case class Accuracy(value: Int) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "accuracy", "value" -> value)
  }
  final case class Allow(value: String) extends DisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "allow", "value" -> value)
  }
  final case class Append(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "append", "value" -> value)
  }
  final case class AuditLog() extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "audit_log")
  }
  final case class Block() extends DisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "block")
  }
  final case class Capture() extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "capture")
  }
  case object Chain extends FlowAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "chain")
  }
  
  sealed trait CtlAction extends Action with NeedRunAction {
    def json: JsValue
    override def isCtl: Boolean = true
  }
  object CtlAction {
    final case class AuditEngine(value: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "audit_engine", "value" -> value)
    }
    final case class AuditLogParts(parts: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "audit_log_parts", "parts" -> parts)
    }
    final case class RequestBodyProcessor(value: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "request_body_processor", "value" -> value)
    }
    final case class ForceRequestBodyVariable(value: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "force_request_body_variable", "value" -> value)
    }
    final case class RequestBodyAccess(value: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "request_body_access", "value" -> value)
    }
    final case class RuleEngine(value: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "rule_engine", "value" -> value)
    }
    final case class RuleRemoveByTag(tag: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "rule_remove_by_tag", "tag" -> tag)
    }
    final case class RuleRemoveById(id: Int) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "rule_remove_by_id", "id" -> id)
    }
    final case class RuleRemoveTargetById(id: Int, target: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "rule_remove_target_by_id", "id" -> id, "target" -> target)
    }
    final case class RuleRemoveTargetByTag(tag: String, target: String) extends CtlAction {
      def json: JsValue = Json.obj("type" -> "CtlAction", "action_type" -> "rule_remove_target_by_tag", "tag" -> tag, "target" -> target)
    }
  }
  
  case object Deny extends FlowAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "deny")
  }
  final case class DeprecateVar(expr: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "deprecate_var", "expr" -> expr)
  }
  case object Drop extends FlowAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "drop")
  }
  final case class Exec(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "exec", "value" -> value)
  }
  final case class ExpireVar(expr: String) extends NonDisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "expire_var", "expr" -> expr)
  }
  final case class Id(value: Int) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "id", "value" -> value)
  }
  final case class InitCol(value: String) extends NonDisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "init_col", "value" -> value)
  }
  final case class LogData(value: String) extends NonDisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "log_data", "value" -> value)
  }
  case object Log extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "log")
  }
  final case class Maturity(value: Int) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "maturity", "value" -> value)
  }
  final case class Msg(value: String) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "msg", "value" -> value)
  }
  case object MultiMatch extends NonDisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "multi_match")
  }
  case object NoAuditLog extends NonDisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "no_audit_log")
  }
  case object NoLog extends NonDisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "no_log")
  }
  case object Pass extends FlowAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "pass")
  }
  final case class Pause(value: Int) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "pause", "value" -> value)
  }
  final case class Phase(value: Int) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "phase", "value" -> value)
  }
  final case class Prepend(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "prepend", "value" -> value)
  }
  final case class Proxy(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "proxy", "value" -> value)
  }
  final case class Redirect(value: String) extends DisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "redirect", "value" -> value)
  }
  final case class Rev(value: String) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "rev", "value" -> value)
  }
  final case class SanitiseArg(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "sanitise_arg", "value" -> value)
  }
  final case class SanitiseMatchedBytes(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "sanitise_matched_bytes", "value" -> value)
  }
  final case class SanitiseMatched() extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "sanitise_matched")
  }
  final case class SanitiseRequestHeader(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "sanitise_request_header", "value" -> value)
  }
  final case class SanitiseResponseHeader(value: String) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "sanitise_response_header", "value" -> value)
  }
  final case class SetEnv(value: String) extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "set_env", "value" -> value)
  }
  final case class SetRsc(value: String) extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "set_rsc", "value" -> value)
  }
  final case class SetSid(value: String) extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "set_sid", "value" -> value)
  }
  final case class SetUid(value: String) extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "set_uid", "value" -> value)
  }
  final case class SetVar(expr: String) extends NonDisruptiveAction with NeedRunAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "set_var", "expr" -> expr)
  }
  final case class Severity(value: SeverityValue) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "severity", "value" -> value.toString)
  }
  final case class SkipAfter(marker: String) extends FlowAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "skip_after", "marker" -> marker)
  }
  final case class Skip(count: Int) extends FlowAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "skip", "count" -> count)
  }
  final case class Status(code: Int) extends DataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "status", "code" -> code)
  }
  final case class Tag(value: String) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "tag", "value" -> value)
  }
  final case class Ver(value: String) extends MetaDataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "ver", "value" -> value)
  }
  final case class Xmlns(value: String) extends DataAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "xmlns", "value" -> value)
  }
  final case class Transform(name: String) extends NonDisruptiveAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "transform", "name" -> name)
  }
  final case class Raw(name: String, value: Option[String]) extends UnsupportedAction {
    def json: JsValue = Json.obj("type" -> "Action", "action_type" -> "raw", "name" -> name, "value" -> value)
  }
}

sealed trait SeverityValue extends AstNode {
  def json: JsValue
}
object SeverityValue {

  case object Emergency extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "emergency")
  }
  case object Alert extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "alert")
  }
  case object Critical extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "critical")
  }
  case object Error extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "error")
  }
  case object Warning extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "warning")
  }
  case object Notice extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "notice")
  }
  case object Info extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "info")
  }
  case object Debug extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> "debug")
  }
  final case class Numeric(value: Int) extends SeverityValue {
    def json: JsValue = Json.obj("type" -> "SeverityValue", "value" -> value)
  }

  def apply(value: String): SeverityValue = {
    import com.cloud.apim.seclang.impl.utils.Implicits._
    value.toLowerCase match {
      case "emergency" | "0" => SeverityValue.Emergency
      case "alert" | "1" => SeverityValue.Alert
      case "critical" | "2" => SeverityValue.Critical
      case "error" | "3" => SeverityValue.Error
      case "warning" | "4" => SeverityValue.Warning
      case "notice" | "5" => SeverityValue.Notice
      case "info" | "6" => SeverityValue.Info
      case "debug" | "7" => SeverityValue.Debug
      case n => SeverityValue.Numeric(n.toIntOpt.getOrElse(0))
    }
  }
}

object RequestContext {

  // the subtype characters RFC 6838 allows, "+" included so that application/vc+ld+json matches
  private val StructuredJson = "^application/[a-z0-9.!#$&_^+-]+\\+json$".r
  private val AwsJson        = "^application/x-amz-json-1\\.[01]$".r

  /** `application/json`, `text/json`, any `+json` suffixed application type, and the AWS JSON types. Lowercase in. */
  def isJsonContentType(contentType: String): Boolean = {
    val mediaType = contentType.split(';').head.trim
    contentType.contains("application/json") || contentType.contains("text/json") ||
      StructuredJson.pattern.matcher(mediaType).matches() || AwsJson.pattern.matcher(mediaType).matches()
  }

  // by type and not with the extractors: they change from a version of play-json to the next, and the
  // host brings its own
  def jsToStr(js: JsValue): List[String] = js match {
    case s: JsString => List(s.value)
    case JsNull => List("null")
    case n: JsNumber => List(n.value.toString())
    case b: JsBoolean => List(b.value.toString)
    case other => List(Json.stringify(other))
  }

  /** The name of a value a JSON document gives no name to: one in an array, or the document itself. */
  val UnnamedJsonArg = "json"

  /**
   * The arguments a JSON document gives: the fields of an object, by name.
   *
   * An array is read as its elements, so the fields of the objects of a batch have the names they
   * have when one is sent alone, and a rule or an exclusion on a field holds for both.
   */
  def jsonArgs(document: JsValue): Map[String, List[String]] = {
    val args = scala.collection.mutable.LinkedHashMap.empty[String, scala.collection.mutable.ListBuffer[String]]
    def add(name: String, value: JsValue): Unit =
      args.getOrElseUpdate(name, scala.collection.mutable.ListBuffer.empty[String]) ++= jsToStr(value)
    // no recursion: the sender decides how deep it goes
    var pending: List[JsValue] = List(document)
    while (pending.nonEmpty) {
      val current = pending.head
      pending = pending.tail
      current match {
        case o: JsObject => o.value.foreach { case (name, value) => add(name, value) }
        case a: JsArray  => pending = a.value.toList ::: pending
        case value       => add(UnnamedJsonArg, value)
      }
    }
    args.map { case (name, values) => (name, values.toList) }.toMap
  }

  def deepMerge(m1: Map[String, List[String]], m2: Map[String, List[String]]): Map[String, List[String]] = {
    (m1.keySet ++ m2.keySet).iterator.map { k =>
      k -> (m1.getOrElse(k, Nil) ++ m2.getOrElse(k, Nil))
    }.toMap
  }
}

object Headers {
  val empty = Headers(Map.empty)
}

final case class Headers(underlying: Map[String, List[String]]) {
  private val index: Map[String, List[String]] =
    underlying.map { case (k, v) => k.toLowerCase(Locale.ROOT) -> v }
  def getOne(name: String): Option[String] = get(name).lastOption
  def get(name: String): List[String] = index.getOrElse(name.toLowerCase(Locale.ROOT), Nil)
  def keySet: Set[String] = underlying.keySet
  def toList: List[(String, List[String])] = underlying.toList
}

final case class RequestContext(
  requestId: String = s"${System.currentTimeMillis}.${"%06d".format(scala.util.Random.nextInt(1000000))}",
  method: String,
  uri: String,
  headers: Headers = Headers.empty,
  cookies: Map[String, List[String]] = Map.empty,
  query: Map[String, List[String]] = Map.empty,
  body: Option[ByteString] = None,
  status: Option[Int] = None, // when used as response
  statusTxt: Option[String] = None, // when used as response
  startTime: Long = System.currentTimeMillis(),
  remoteAddr: String = "0.0.0.0",
  remotePort: Int = 1234,
  protocol: String = "HTTP/1.1",
  secure: Boolean = false,
  variables: Map[String, String] = Map.empty,
  // what ctl:requestBodyProcessor forced (JSON, XML, URLENCODED, MULTIPART), over what the Content-Type says
  bodyProcessor: Option[String] = None,
) {

  // the shape before bodyProcessor, kept for the Java DSL and for code compiled against it
  def this(requestId: String, method: String, uri: String, headers: Headers, cookies: Map[String, List[String]], query: Map[String, List[String]], body: Option[ByteString], status: Option[Int], statusTxt: Option[String], startTime: Long, remoteAddr: String, remotePort: Int, protocol: String, secure: Boolean, variables: Map[String, String]) =
    this(requestId, method, uri, headers, cookies, query, body, status, statusTxt, startTime, remoteAddr, remotePort, protocol, secure, variables, None)

  lazy val isResponse: Boolean = status.isDefined
  lazy val isRequest: Boolean = !isResponse
  lazy val requestLine: String = s"${method.toUpperCase()} ${uri} ${protocol}"
  lazy val hasBody: Boolean = body.isDefined
  lazy val fullRequest: String = {
    val headersLines = headers.underlying.toSeq.flatMap(k => k._2.map(v => s"${k._1}: ${v}")).mkString("\n")
    val bodyLines = if (hasBody) s"\n\n${body.get.utf8String}" else ""
    s"""${requestLine}\n${headersLines}${bodyLines}""".stripMargin
  }
  lazy val uriRaw: String = {
    val host = headers.getOne("Host").orElse(headers.getOne("host")).getOrElse("")
    s"${if (secure) "https" else "http"}://$host$uri"
  }
  lazy val statusLine: String = {
    s"${protocol} ${status.getOrElse("0")} ${statusTxt.orElse(StatusCodes.get(status.getOrElse(0))).getOrElse("--")}"
  }
  lazy val user: Option[String] = {
    headers.getOne("Authorization").orElse(headers.getOne("authorization")).collect {
      case auth if auth.startsWith("Basic ") => Try(new String(Base64.getDecoder.decode(auth.substring("Basic ".length).split(":")(0)), StandardCharsets.UTF_8)).getOrElse("")
    }.filter(_.nonEmpty)
  }
  lazy val (rawPath, path, rawQuery) = {
    if (method.toLowerCase == "connect") {
      (uri, uri, "")
    } else {
      Try(new java.net.URI(uri)) match {
        case Success(uri) => (uri.getRawPath, uri.getPath, uri.getRawQuery)
        case Failure(e) => {
          val ur = if (!uri.startsWith("/")) {
            uri.replaceFirst("https://", "").replaceFirst("http://", "").split("/").tail.mkString("/")
          } else {
            uri
          }
          val parts = ur.split("\\?")
          val p = parts.headOption.getOrElse("")
          val rq = parts.tail.mkString("?")
          (ur, p, rq)
        }
      }
    }
  }
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  /** What the query gives, and the body when it is a form. */
  private lazy val paramArgs: Map[String, List[String]] = {
    body match {
      case Some(body) if isXwwwFormUrlEncoded => {
        val bodyArgs = FormUrlEncoded.parse(body.utf8String)
        RequestContext.deepMerge(query, bodyArgs)
      }
      case Some(body) if isMultipartFormData => {
        val multipartArgs = MultipartVars.multipartPartValuesFromCtx(body.utf8String, contentType).getOrElse(Map.empty)
        RequestContext.deepMerge(query, multipartArgs)
      }
      case _ => query
    }
  }
  /** The fields of a JSON body come with the parameters of the query, and never instead of them. */
  lazy val args: Map[String, List[String]] =
    if (jsonBodyMap.isEmpty) paramArgs else RequestContext.deepMerge(paramArgs, jsonBodyMap)
  lazy val flatArgs: List[String] = args.toList.flatMap(_._2)
  /**
   * The names of the arguments, as many times as each parameter was sent.
   *
   * A field of a JSON body counts once, whatever the number of elements of an array that have it: the
   * rules that look for a parameter sent twice count these names.
   */
  lazy val argsNames: List[String] =
    paramArgs.toList.flatMap { case (name, values) => values.map(_ => name) } ++ jsonBodyMap.keys.filterNot(paramArgs.contains)
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  lazy val contentType: Option[String] = {
    headers.getOne("Content-Type").orElse(headers.getOne("content-type"))
  }
  lazy val contentLength: Option[String] = {
    headers.getOne("Content-Length").orElse(headers.getOne("content-length"))
  }
  lazy val auth: Option[String] = {
    headers.getOne("Authorization").orElse(headers.getOne("authorization"))
  }
  lazy val authType: Option[String] = {
    auth.filter(_.contains(" ")).flatMap(_.split(" ").headOption)
  }
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  /** The context as a rule sees it once `ctl:requestBodyProcessor` has picked the body processor. */
  def withBodyProcessor(processor: Option[String]): RequestContext =
    if (processor == bodyProcessor) this else copy(bodyProcessor = processor)

  /**
   * How the body is read: what `ctl:requestBodyProcessor` forced, or else what the Content-Type says.
   *
   * JSON covers every `+json` structured syntax suffix (RFC 6839: `application/vnd.api+json`,
   * `application/problem+json`, ...) and the AWS JSON types, the ones CRS 4 forces to JSON with
   * rules 901360 and 901370. Without them a JSON:API body was never split into `ARGS`, and every
   * rule inspecting `ARGS` missed what it carried.
   */
  lazy val effectiveBodyProcessor: Option[String] = bodyProcessor.map(_.trim.toUpperCase).filter(_.nonEmpty).orElse {
    contentType.map(_.toLowerCase).collect {
      case ct if ct.contains("application/www-form-urlencoded") || ct.contains("application/x-www-form-urlencoded") => "URLENCODED"
      case ct if ct.contains("multipart/form-data")                                                                 => "MULTIPART"
      case ct if ct.contains("application/xml") || ct.contains("text/xml")                                          => "XML"
      case ct if RequestContext.isJsonContentType(ct)                                                               => "JSON"
    }
  }
  lazy val isXwwwFormUrlEncoded: Boolean = effectiveBodyProcessor.contains("URLENCODED")
  lazy val isWwwFormUrlEncoded: Boolean  = isXwwwFormUrlEncoded
  lazy val wwwFormEncodedBody: Option[Map[String, List[String]]] = {
    body match {
      case Some(body) if isXwwwFormUrlEncoded => Some(FormUrlEncoded.parse(body.utf8String))
      case _ => None
    }
  }
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  lazy val isXml: Boolean = effectiveBodyProcessor.contains("XML")
  lazy val xmlBody: Option[Map[String, List[String]]] = {
    body match {
      case Some(body) if isXml => Some(SimpleXmlSelector.selectAttributesAndText(body.utf8String))
      case _ => None
    }
  }
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  lazy val isJson: Boolean = effectiveBodyProcessor.contains("JSON")
  lazy val jsonBody: Option[JsValue] = {
    body match {
      case Some(body) if isJson => Try(Json.parse(body.utf8String)).toOption
      case _ => None
    }
  }
  lazy val jsonBodyMap: Map[String, List[String]] = {
    try {
      jsonBody.map(RequestContext.jsonArgs).getOrElse(Map.empty)
    } catch {
      case t: Throwable => Map.empty
    }
  }
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  lazy val isMultipartFormData: Boolean = effectiveBodyProcessor.contains("MULTIPART")
  lazy val multipartFormDataBody: Option[Map[String, List[String]]] = {
    body match {
      case Some(body) if isMultipartFormData => MultipartVars.multipartPartHeadersFromCtx(body.utf8String, contentType)
      case _ => None
    }
  }
  // Parse files and filesNames in a single pass to avoid double body parsing
  private lazy val filesAndNames: (List[String], List[String]) = {
    body match {
      case Some(body) if isMultipartFormData =>
        val (files, names) = body.utf8String.linesIterator.foldLeft((List.empty[String], List.empty[String])) {
          case ((fileAcc, nameAcc), line) =>
            MultipartVars.disposition(line).filter(_.contains("filename")) match {
              case Some(params) =>
                val file = params.get("filename").filter(_.nonEmpty)
                val name = params.get("name").filter(_.nonEmpty)
                (file.toList ::: fileAcc, name.toList ::: nameAcc)
              case None => (fileAcc, nameAcc)
            }
        }
        (files.reverse, names.reverse)
      case _ => (List.empty, List.empty)
    }
  }
  lazy val files: List[String] = filesAndNames._1
  lazy val filesNames: List[String] = filesAndNames._2
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  lazy val requestBodyProcessor: List[String] = effectiveBodyProcessor.toList
  //////////////////////////////////////////////////////////////////////////////////////////////////////////////////////
  def json: JsValue = Json.obj(
    "requestId" -> requestId,
    "method" -> method,
    "uri" -> uri,
    "headers" -> headers.underlying,
    "cookies" -> cookies,
    "query" -> query,
    "body" -> body.map(v => JsString(v.raw)).getOrElse(JsNull).as[JsValue],
    "status" -> status,
    "statusTxt" -> statusTxt,
    "startTime" -> startTime,
    "remoteAddr" -> remoteAddr,
    "remotePort" -> remotePort,
    "protocol" -> protocol,
    "secure" -> secure,
    "variables" -> variables,
    "bodyProcessor" -> bodyProcessor,
  )
}

sealed trait Disposition {
  def json: JsValue
}
object Disposition {
  case object Continue extends Disposition {
    def json: JsValue = Json.obj("type" -> "Disposition", "action_type" -> "continue")
  }
  final case class Block(status: Int, msg: Option[String], ruleId: Option[Int]) extends Disposition {
    val message = msg.getOrElse("--")
    val id = ruleId.getOrElse(0)
    def json: JsValue = Json.obj("type" -> "Disposition", "action_type" -> "block", "status" -> status, "msg" -> message, "rule_id" -> id)
  }
}

final case class MatchEvent(
    ruleId: Option[Int],
    msg: Option[String],
    logs: List[String],
    phase: Int,
    raw: String
) {
  def simpleJson: JsValue = {
    JsString(s"phase=${phase} rule_id=${ruleId.getOrElse(0)} - ${msg.getOrElse("no msg")}")
  }
  def json: JsValue = {
    val message = msg.getOrElse("--")
    Json.obj(
      "rule_id" -> ruleId,
      "msg" -> message,
      "phase" -> phase,
      "logs" -> logs,
      "raw" -> raw
    )
  }
}

final case class EngineResult(
    disposition: Disposition,
    events: List[MatchEvent]
) {
  def display(): String = {
    s"${disposition}\n${events.filter(_.msg.isDefined).map(e => s"  - match phase=${e.phase} rule_id=${e.ruleId.getOrElse(0)} - ${e.msg.getOrElse("no msg")}").mkString("\n")}"
  }
  def displayPrintln(): EngineResult = {
    println(display())
    this
  }
  def json: JsValue = Json.obj(
    "disposition" -> disposition.json,
    "events" -> JsArray(events.filter(_.msg.isDefined).map(_.simpleJson))
  )
}

object RuntimeState {
  // Single pattern to capture all %{...} expressions - O(n) single pass
  private val AllExpr: Regex = RegexPool.regex("""(?i)%\{([a-z0-9_.:-]+)\}""")
}
// geoMap holds the GEO collection, keyed in lower case like txMap. it is filled by @geoLookup and
// mutable on purpose: an operator cannot return a new state, and a chain that fails after the
// lookup must not forget it
final case class RuntimeState(mode: EngineMode, webAppId: Option[String], disabledIds: Set[Int], events: List[MatchEvent], txMap: TrieMap[String, String], envMap: TrieMap[String, String], uidRef: AtomicReference[String], logs: List[String], removedTargetsByTag: Map[String, Set[String]] = Map.empty, matchedVarsLists: TrieMap[String, Seq[String]] = new TrieMap[String, Seq[String]](), disabledTags: Set[String] = Set.empty, removedTargetsById: Map[Int, Set[String]] = Map.empty, geoMap: TrieMap[String, String] = new TrieMap[String, String](), bodyProcessor: Option[String] = None) {

  def evalTxExpressions(input: String): String = {
    if (!input.contains("%{")) return input
    try {
      RuntimeState.AllExpr.replaceAllIn(input, m => {
        val fullKey = m.group(1).toLowerCase
        fullKey match {
          case "matched_var" => java.util.regex.Matcher.quoteReplacement(txMap.getOrElse("matched_var", "--"))
          case "matched_var_name" => java.util.regex.Matcher.quoteReplacement(txMap.getOrElse("matched_var_name", "--"))
          case key if key.startsWith("tx.") => java.util.regex.Matcher.quoteReplacement(txMap.getOrElse(key.substring(3), m.matched))
          case key if key.startsWith("request_headers.") => java.util.regex.Matcher.quoteReplacement(txMap.getOrElse(key, m.matched))
          case key if key.startsWith("args.") => java.util.regex.Matcher.quoteReplacement(txMap.getOrElse(key, m.matched))
          case key if key.startsWith("geo.") => java.util.regex.Matcher.quoteReplacement(geoMap.getOrElse(key.substring(4), m.matched))
          case _ => m.matched
        }
      })
    } catch {
      case _: Throwable => input
    }
  }
}

final case class SecLangEngineConfig(debugRules: List[Int], includeRawRule: Boolean = false, includeComments: Boolean = false)

object SecLangEngineConfig {
  val default = SecLangEngineConfig(debugRules = List.empty, false, false)
  val test = SecLangEngineConfig(debugRules = List.empty, true, false)
}

sealed trait CompiledItem

final case class RuleChain(rules: List[SecRule]) extends CompiledItem {
  require(rules.nonEmpty)
  lazy val phase: Int = rules.head.phase
  lazy val id: Option[Int] = rules.last.id.orElse(rules.head.id)
}

final case class MarkerItem(name: String) extends CompiledItem
final case class ActionItem(action: SecAction) extends CompiledItem {
  lazy val phase: Int = action.phase
  lazy val id: Option[Int] = action.id
}

sealed trait EngineMode {
  def isOff: Boolean = this == EngineMode.Off
  def isOn: Boolean = !isOff
  def isDetectionOnly: Boolean = this == EngineMode.DetectionOnly
  def isBlocking: Boolean = this == EngineMode.On
}
object EngineMode {
  case object Off extends EngineMode
  case object On extends EngineMode
  case object DetectionOnly extends EngineMode
  def apply(str: String): EngineMode = str.toLowerCase match {
    case "on" => On
    case "detectiononly" => DetectionOnly
    case _ => Off
  }
}

/** The targets a `SecRuleUpdateTargetBy*` adds to a rule, and the ones it takes away from it. */
final case class TargetUpdate(added: List[Variable], excluded: List[Variable])

/**
 * What a program says about rules it does not necessarily contain.
 *
 * A configuration is compiled one entry at a time and composed afterwards, and a preset is compiled
 * on its own long before anyone references it — so an exclusion and the rule it excludes almost
 * never share a compilation unit, and with the CRS they never do. `SecRuleRemoveById` already
 * crossed that boundary, through the runtime `containsRemovedRuleId` check. The other four
 * directives were applied at compile time only, which meant they worked in a single-string test and
 * silently did nothing in the one arrangement anybody deploys: a preset, plus a few lines of local
 * tuning. Carrying all five here puts them on the same footing.
 */
final case class RuleExclusions(
  removedIds: Set[Int] = Set.empty,
  removedTags: Set[String] = Set.empty,
  removedMsgs: Set[String] = Set.empty,
  updatedTargetsById: Map[Int, TargetUpdate] = Map.empty,
  updatedTargetsByTag: Map[String, TargetUpdate] = Map.empty,
  updatedTargetsByMsg: Map[String, TargetUpdate] = Map.empty,
) {

  /** The hot path asks this first: with nothing declared anywhere, no rule pays for the feature. */
  val isEmpty: Boolean =
    removedIds.isEmpty && removedTags.isEmpty && removedMsgs.isEmpty &&
      updatedTargetsById.isEmpty && updatedTargetsByTag.isEmpty && updatedTargetsByMsg.isEmpty

  val hasTargetUpdates: Boolean =
    updatedTargetsById.nonEmpty || updatedTargetsByTag.nonEmpty || updatedTargetsByMsg.nonEmpty

  val hasRemovals: Boolean = removedIds.nonEmpty || removedTags.nonEmpty || removedMsgs.nonEmpty

  def ++(other: RuleExclusions): RuleExclusions = RuleExclusions(
    removedIds ++ other.removedIds,
    removedTags ++ other.removedTags,
    removedMsgs ++ other.removedMsgs,
    updatedTargetsById ++ other.updatedTargetsById,
    updatedTargetsByTag ++ other.updatedTargetsByTag,
    updatedTargetsByMsg ++ other.updatedTargetsByMsg,
  )

  def removes(id: Option[Int], tags: Iterable[String], msgs: Iterable[String]): Boolean =
    hasRemovals && (
      id.exists(removedIds.contains) ||
        tags.exists(removedTags.contains) ||
        msgs.exists(removedMsgs.contains)
    )

  /** Every update that names this rule, by id, by tag or by message. */
  def targetUpdatesFor(id: Option[Int], tags: Iterable[String], msgs: Iterable[String]): List[TargetUpdate] =
    if (!hasTargetUpdates) Nil
    else {
      id.flatMap(updatedTargetsById.get).toList :::
        tags.flatMap(updatedTargetsByTag.get).toList :::
        msgs.flatMap(updatedTargetsByMsg.get).toList
    }
}

object RuleExclusions {
  val empty: RuleExclusions = RuleExclusions()
}

sealed trait CompiledProgram {
  def mode: Option[EngineMode]
  def webAppId: Option[String]
  def hash: String
  def itemsForPhase(phase: Int): Vector[CompiledItem]
  def containsRemovedRuleId(id: Int): Boolean
  def exclusions: RuleExclusions
}

final case class SimpleCompiledProgram(
  itemsByPhase: Map[Int, Vector[CompiledItem]],
  removedRuleIds: Set[Int],
  mode: Option[EngineMode],
  webAppId: Option[String],
  hash: String,
  exclusions: RuleExclusions = RuleExclusions.empty,
) extends CompiledProgram {
  def itemsForPhase(phase: Int): Vector[CompiledItem] = itemsByPhase.getOrElse(phase, Vector.empty)
  def containsRemovedRuleId(id: Int): Boolean = removedRuleIds.contains(id)
}

final case class ComposedCompiledProgram(programs: List[CompiledProgram]) extends CompiledProgram {
  def mode: Option[EngineMode] = programs.flatMap(_.mode).lastOption
  def webAppId: Option[String] = programs.flatMap(_.webAppId).lastOption
  def hash: String = HashUtilsFast.sha512Hex(programs.map(_.hash).mkString("."))
  def itemsForPhase(phase: Int): Vector[CompiledItem] = programs.flatMap(_.itemsForPhase(phase)).toVector
  def containsRemovedRuleId(id: Int): Boolean = programs.exists(_.containsRemovedRuleId(id))
  // folded once, not once per rule: this is read on the hot path for every chain of every request
  lazy val exclusions: RuleExclusions = programs.map(_.exclusions).foldLeft(RuleExclusions.empty)(_ ++ _)
}

trait SecLangIntegration {
  def logDebug(msg: String): Unit
  def logInfo(msg: String): Unit
  def logAudit(msg: String): Unit
  def logError(msg: String): Unit
  def getEnv: Map[String, String]
  def getExternalPreset(name: String): Option[SecLangPreset]
  def getCachedProgram(key: String): Option[CompiledProgram]
  def putCachedProgram(key: String, program: CompiledProgram, ttl: FiniteDuration): Unit
  def removeCachedProgram(key: String): Unit
  def audit(ruleId: Int, context: RequestContext, state: RuntimeState, phase: Int, msg: String, logdata: List[String]): Unit
  /**
   * Locates an address for `@geoLookup`, which fills the `GEO` collection with the result.
   *
   * The engine owns no database: this is the host's. It is called synchronously during rule
   * evaluation, so it must answer from memory (a local database, or a cache the host warmed) and
   * never wait on the network. `None` means the address could not be located: the operator does
   * not match and `GEO` keeps what it held.
   *
   * Keys follow ModSecurity's `GEO` collection and are read case-insensitively: `COUNTRY_CODE`,
   * `COUNTRY_CODE3`, `COUNTRY_NAME`, `COUNTRY_CONTINENT`, `REGION`, `CITY`, `POSTAL_CODE`,
   * `LATITUDE`, `LONGITUDE`, `DMA_CODE`, `AREA_CODE`. A host may add its own.
   */
  def geoLookup(address: String): Option[Map[String, String]] = None
  /**
   * Whether `address` is listed in the DNS blocklist `zone`, for `@rbl`.
   *
   * Called synchronously during rule evaluation, so it must answer from what the host already knows
   * (a cache it warms asynchronously) and never wait on a DNS query. `false` covers both "not
   * listed" and "not known yet": a blocklist that cannot be reached must never block anyone.
   */
  def rblLookup(address: String, zone: String): Boolean = false
}

class DefaultSecLangIntegration(maxCacheItems: Int = 1000, externalPresets: Map[String, SecLangPreset] = Map.empty) extends SecLangIntegration {

  private val cache = Scaffeine()
    .expireAfter[String, (CompiledProgram, FiniteDuration)](
      create = (key, value) => value._2,
      update = (key, value, currentDuration) => currentDuration,
      read = (key, value, currentDuration) => currentDuration
    )
    .maximumSize(maxCacheItems)
    .build[String, (CompiledProgram, FiniteDuration)]()

  def logDebug(msg: String): Unit = println(s"[Debug]: $msg")
  def logInfo(msg: String): Unit = println(s"[Info]: $msg")
  def logAudit(msg: String): Unit = println(s"[Audit]: $msg")
  def logError(msg: String): Unit = println(s"[Error]: $msg")
  def getEnv: Map[String, String] = sys.env

  def getExternalPreset(name: String): Option[SecLangPreset] = externalPresets.get(name)
  def getCachedProgram(key: String): Option[CompiledProgram] = cache.getIfPresent(key).map(_._1)
  def putCachedProgram(key: String, program: CompiledProgram, ttl: FiniteDuration): Unit = cache.put(key, (program, ttl))
  def removeCachedProgram(key: String): Unit = cache.invalidate(key)
  def audit(ruleId: Int, context: RequestContext, state: RuntimeState, phase: Int, msg: String, logdata: List[String]): Unit = {
  }
}

class DefaultNoCacheSecLangIntegration(maxCacheItems: Int = 10, externalPresets: Map[String, SecLangPreset] = Map.empty) extends SecLangIntegration {

  private val cache = new TrieMap[String, (CompiledProgram, FiniteDuration)]()

  def logDebug(msg: String): Unit = println(s"[Debug]: $msg")
  def logInfo(msg: String): Unit = println(s"[Info]: $msg")
  def logAudit(msg: String): Unit = println(s"[Audit]: $msg")
  def logError(msg: String): Unit = println(s"[Error]: $msg")
  def getEnv: Map[String, String] = sys.env

  def getExternalPreset(name: String): Option[SecLangPreset] = externalPresets.get(name)
  def getCachedProgram(key: String): Option[CompiledProgram] = cache.get(key).map(_._1)
  def putCachedProgram(key: String, program: CompiledProgram, ttl: FiniteDuration): Unit = cache.put(key, (program, ttl))
  def removeCachedProgram(key: String): Unit = cache.remove(key)
  def audit(ruleId: Int, context: RequestContext, state: RuntimeState, phase: Int, msg: String, logdata: List[String]): Unit = {
  }
}

class NoLogSecLangIntegration(maxCacheItems: Int = 1000) extends DefaultSecLangIntegration(maxCacheItems) {
  override def logDebug(msg: String): Unit = ()
  override def logInfo(msg: String): Unit = ()
  override def logAudit(msg: String): Unit = ()
  override def logError(msg: String): Unit = ()
}
object DefaultNoCacheSecLangIntegration {
  val default = new DefaultNoCacheSecLangIntegration()
}
object DefaultSecLangIntegration {
  val default = new DefaultSecLangIntegration()
  def apply(maxCacheItems: Int = 1000): DefaultSecLangIntegration = new DefaultSecLangIntegration(maxCacheItems)
}

final case class SecLangPreset(name: String, program: CompiledProgram, files: Map[String, String])

object SecLangPreset {
  def withNoFiles(name: String, rules: String, includeRawRule: Boolean = false, includeComments: Boolean = false): SecLangPreset = {
    val parsed = AntlrParser.parse(rules, includeRawRule, includeComments).toOption.get
    val program = Compiler.compileUnsafe(parsed)
    SecLangPreset(name, program, Map.empty)
  }
  def withFiles(name: String, rules: String, files: Map[String, String], includeRawRule: Boolean = false, includeComments: Boolean = false): SecLangPreset = {
    val parsed = AntlrParser.parse(rules, includeRawRule, includeComments).toOption.get
    val program = Compiler.compileUnsafe(parsed)
    SecLangPreset(name, program, files)
  }
  def fromSource(name: String, rulesSource: ConfigurationSourceList = ConfigurationSourceList.empty, filesSource: FilesSourceList, includeRawRule: Boolean = false, includeComments: Boolean = false): SecLangPreset = {
    SecLangPreset(
      name = name,
      program = Compiler.compileUnsafe(Configuration.fromList(rulesSource, includeRawRule, includeComments)),
      files = filesSource.sources.map(_.getFiles()).reduce((a, b) => a ++ b)
    )
  }
  def withNoFilesSafe(name: String, rules: String, includeRawRule: Boolean = false, includeComments: Boolean = false): Either[SecLangError, SecLangPreset] = {
    val parsed = AntlrParser.parse(rules, includeRawRule, includeComments).toOption.get
    Compiler.compile(parsed) match {
      case Left(err) => Left(err)
      case Right(program) => Right(SecLangPreset(name, program, Map.empty))
    }
  }
  def withFilesSafe(name: String, rules: String, files: Map[String, String], includeRawRule: Boolean = false, includeComments: Boolean = false): Either[SecLangError, SecLangPreset] = {
    val parsed = AntlrParser.parse(rules, includeRawRule, includeComments).toOption.get
    Compiler.compile(parsed) match {
      case Left(err) => Left(err)
      case Right(program) => Right(SecLangPreset(name, program, files))
    }
  }
  def fromSourceSafe(name: String, rulesSource: ConfigurationSourceList = ConfigurationSourceList.empty, filesSource: FilesSourceList, includeRawRule: Boolean = false, includeComments: Boolean = false): Either[SecLangError, SecLangPreset] = {
    Compiler.compile(Configuration.fromList(rulesSource, includeRawRule, includeComments)) match {
      case Left(err) => Left(err)
      case Right(program) => Right(SecLangPreset(
        name = name,
        program = program,
        files = filesSource.sources.map(_.getFiles()).reduce((a, b) => a ++ b)
      ))
    }
  }
}

sealed trait SecLangError {
  def msg: String
  def throwable: Throwable = new RuntimeException(msg)
}
case class ParseError(t: Throwable) extends SecLangError {
  override def msg: String = throwable.getMessage
  override def throwable: Throwable = t
}
case class CompileError(t: Throwable) extends SecLangError {
  override def msg: String = throwable.getMessage
  override def throwable: Throwable = t
}
case class EvaluationError(t: Throwable) extends SecLangError {
  override def msg: String = throwable.getMessage
  override def throwable: Throwable = t
}
