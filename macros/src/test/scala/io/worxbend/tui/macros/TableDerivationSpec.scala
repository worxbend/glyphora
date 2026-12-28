package io.worxbend.tui.macros

import java.time.{Duration, LocalDate, LocalDateTime, LocalTime}

import org.scalatest.funsuite.AnyFunSuite

final class TableDerivationSpec extends AnyFunSuite:

  private final case class ServiceRow(
      serviceName: String,
      userID: Int,
      uptimeSec: Long,
      errorRate: Double,
      cost: BigDecimal,
      healthy: Boolean,
      createdAt: LocalDate,
      lastCheck: LocalTime,
      updatedAt: LocalDateTime,
      latency: Duration,
      notes: Option[String],
      retryCount: Option[Int],
  )

  private enum Severity:
    case Low, High

  private object Severity:
    given TableCellType[Severity] = TableCellType[Severity](TableColumnAlign.Center)(_.toString)(_.ordinal - _.ordinal)

  private final case class AlertRow(severity: Severity, message: String)

  test("deriveTable humanizes camelCase and snake_case headers with zero reflection"):
    assert(TableSpec.humanize("firstName") == "First Name")
    assert(TableSpec.humanize("userID") == "User ID")
    assert(TableSpec.humanize("httpStatusCode") == "Http Status Code")
    assert(TableSpec.humanize("created_at") == "Created At")
    assert(TableSpec.humanize("id") == "Id")
    assert(TableSpec.humanize("") == "")

  test("deriveTable supports all built-in field types with expected alignments, formatting, and sorting"):
    val spec = deriveTable[ServiceRow]
    assert(
      spec.columns.map(_.fieldName) == Seq(
        "serviceName",
        "userID",
        "uptimeSec",
        "errorRate",
        "cost",
        "healthy",
        "createdAt",
        "lastCheck",
        "updatedAt",
        "latency",
        "notes",
        "retryCount",
      )
    )
    assert(
      spec.columns.map(_.header) == Seq(
        "Service Name",
        "User ID",
        "Uptime Sec",
        "Error Rate",
        "Cost",
        "Healthy",
        "Created At",
        "Last Check",
        "Updated At",
        "Latency",
        "Notes",
        "Retry Count",
      )
    )

    val byName = spec.columns.map(c => c.fieldName -> c).toMap
    assert(byName("serviceName").align == TableColumnAlign.Left)
    assert(byName("userID").align == TableColumnAlign.Right)
    assert(byName("uptimeSec").align == TableColumnAlign.Right)
    assert(byName("errorRate").align == TableColumnAlign.Right)
    assert(byName("cost").align == TableColumnAlign.Right)
    assert(byName("healthy").align == TableColumnAlign.Center)
    assert(byName("createdAt").align == TableColumnAlign.Left)
    assert(byName("lastCheck").align == TableColumnAlign.Left)
    assert(byName("updatedAt").align == TableColumnAlign.Left)
    assert(byName("latency").align == TableColumnAlign.Right)
    assert(byName("notes").align == TableColumnAlign.Left)
    assert(byName("retryCount").align == TableColumnAlign.Right)

    val a = ServiceRow(
      "api",
      2,
      100L,
      0.5,
      BigDecimal("10.00"),
      true,
      LocalDate.of(2026, 1, 2),
      LocalTime.of(9, 30),
      LocalDateTime.of(2026, 1, 2, 9, 30),
      Duration.ofMinutes(5),
      None,
      Some(10),
    )
    val b = ServiceRow(
      "Beta",
      10,
      20L,
      0.1,
      BigDecimal("2.50"),
      false,
      LocalDate.of(2026, 1, 1),
      LocalTime.of(8, 0),
      LocalDateTime.of(2026, 1, 1, 8, 0),
      Duration.ofHours(1),
      Some("note"),
      None,
    )

    assert(byName("serviceName").format(a) == "api")
    assert(byName("serviceName").compare(a, b) < 0)
    assert(byName("userID").compare(a, b) < 0)
    assert(byName("uptimeSec").compare(a, b) > 0)
    assert(byName("errorRate").compare(a, b) > 0)
    assert(byName("cost").compare(a, b) > 0)
    assert(byName("healthy").compare(a, b) > 0)
    assert(byName("createdAt").compare(a, b) > 0)
    assert(byName("lastCheck").compare(a, b) > 0)
    assert(byName("updatedAt").compare(a, b) > 0)
    assert(byName("latency").compare(a, b) < 0)
    assert(byName("notes").format(a) == "")
    assert(byName("notes").format(b) == "note")
    assert(byName("notes").compare(a, b) < 0)
    assert(byName("retryCount").compare(b, a) < 0)

  test("rename and hide return updated immutable TableSpecs without mutating the original"):
    val base    = deriveTable[AlertRow]
    val renamed = base.rename("severity", "Level")
    val hidden  = renamed.hide("message")

    assert(base.columns.map(_.header) == Seq("Severity", "Message"))
    assert(renamed.columns.map(_.header) == Seq("Level", "Message"))
    assert(hidden.columns.map(_.header) == Seq("Level"))

  test("custom given TableCellType integrates seamlessly with deriveTable"):
    val spec = deriveTable[AlertRow]
    val low  = AlertRow(Severity.Low, "ok")
    val high = AlertRow(Severity.High, "boom")
    assert(spec.columns.head.align == TableColumnAlign.Center)
    assert(spec.columns.head.format(high) == "High")
    assert(spec.columns.head.compare(low, high) < 0)

  test("missing TableCellType instance fails to compile"):
    assertDoesNotCompile("""
      final case class Unsupported(x: java.io.File)
      deriveTable[Unsupported]
    """)

  test("deriveTable rejects inaccessible fields or mismatched Mirror types at compile time"):
    assertDoesNotCompile("""
      import scala.deriving.Mirror
      final case class Secret(x: String):
        private val y: Int = 1
      given Mirror.ProductOf[Secret] = new Mirror.ProductOf[Secret]:
        type MirroredMonoType    = Secret
        type MirroredLabel       = "Secret"
        type MirroredElemLabels  = ("x", "y")
        type MirroredElemTypes   = (String, Int)
        def fromProduct(p: Product): Secret = Secret(p.productElement(0).asInstanceOf[String])
      deriveTable[Secret]
    """)
    assertDoesNotCompile("""
      import scala.deriving.Mirror
      final case class WrongType(x: String)
      given Mirror.ProductOf[WrongType] = new Mirror.ProductOf[WrongType]:
        type MirroredMonoType    = WrongType
        type MirroredLabel       = "WrongType"
        type MirroredElemLabels  = ("x",)
        type MirroredElemTypes   = (Int,)
        def fromProduct(p: Product): WrongType = WrongType(p.productElement(0).toString)
      deriveTable[WrongType]
    """)
