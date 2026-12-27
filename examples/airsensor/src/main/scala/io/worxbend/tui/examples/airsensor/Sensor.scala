package io.worxbend.tui.examples.airsensor

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Duration as JDuration
import java.util.Locale
import java.util.concurrent.{CompletableFuture, CompletionStage, Flow}
import java.util.concurrent.atomic.AtomicInteger

/** One complete sample from the sensor: everything the dashboard shows, taken at the same instant.
  *
  * A single immutable snapshot rather than one signal per metric. The cards must never disagree with each other, and a
  * value mutated in place is `==` to itself, so `Signal.set` would notify nobody — see the rolling history in
  * `AirSensorApp`.
  */
final case class Reading(co2Ppm: Double, pm25: Double, tvocIndex: Double, temperatureC: Double):

  /** Derived rather than stored, because the device does not report it. */
  def aqi: Double = AirQuality.aqiFromPm25(pm25)

/** The one seam between the app and the outside world.
  *
  * `read()` is called on a background thread and returns `Either` rather than throwing, so a dead sensor is an ordinary
  * value the state machine can render instead of an exception that has to be caught somewhere unhelpful.
  */
trait SensorClient:
  def read(): Either[String, Reading]

/** A scripted sensor that walks a fixed sequence and then repeats it.
  *
  * This is the default, so `./mill examples.airsensor.run` works on a laptop with no device and no network, and so the
  * headless tests are exactly reproducible. Point the app at [[AirGradientClient]] to read a real device.
  */
final class FakeSensor(script: Vector[Either[String, Reading]] = FakeSensor.DefaultScript) extends SensorClient:
  require(script.nonEmpty, "a scripted sensor needs at least one entry")

  // read() runs on an Async worker thread, so the cursor cannot be a plain var
  private val cursor = AtomicInteger(0)

  def read(): Either[String, Reading] =
    script(cursor.getAndIncrement() % script.size)

object FakeSensor:

  /** A small room with the door shut, then opened: CO2 and TVOC climb through every band and fall back, and a burst of
    * particulates crosses the PM2.5 thresholds on the way. Chosen so a reader running the example sees every colour and
    * every band word within a minute rather than a flat green screen.
    */
  val DefaultScript: Vector[Either[String, Reading]] =
    Vector(
      Reading(co2Ppm = 640, pm25 = 4.1, tvocIndex = 72, temperatureC = 21.2),
      Reading(co2Ppm = 715, pm25 = 6.8, tvocIndex = 96, temperatureC = 21.6),
      Reading(co2Ppm = 905, pm25 = 12.4, tvocIndex = 148, temperatureC = 22.1),
      Reading(co2Ppm = 1180, pm25 = 24.9, tvocIndex = 212, temperatureC = 22.8),
      Reading(co2Ppm = 1465, pm25 = 41.2, tvocIndex = 268, temperatureC = 23.4),
      Reading(co2Ppm = 1720, pm25 = 58.6, tvocIndex = 331, temperatureC = 24.1),
      Reading(co2Ppm = 1290, pm25 = 33.5, tvocIndex = 240, temperatureC = 23.6),
      Reading(co2Ppm = 880, pm25 = 11.2, tvocIndex = 130, temperatureC = 22.4),
    ).map(Right(_))

/** Reads an AirGradient ONE over its local HTTP API — `GET http://<device>/measures/current`.
  *
  * Two plain GETs' worth of machinery: no authentication, no dependency, and a five-second timeout so a device that has
  * dropped off the network fails as a message on screen rather than as a frozen poller.
  */
final class AirGradientClient(
    baseUrl: String = "http://airgradient.local",
    httpClient: HttpClient = HttpClient
      .newBuilder()
      .connectTimeout(JDuration.ofSeconds(5))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build(),
) extends SensorClient:

  def read(): Either[String, Reading] =
    AirGradientClient.measuresUri(baseUrl).flatMap(fetch).flatMap(AirGradientClient.readingFrom)

  // Near-identical to `OpenMeteoClient.get` in examples/weather, on purpose: every example has to read end to end on
  // its own, so a shared "http" helper module would cost more than the twelve lines it saved. The only differences
  // that mean anything are the timeout (5s here, 8s there, because a device on the LAN should fail fast), the response
  // byte ceiling, and the error type each one returns.
  private def fetch(uri: URI): Either[String, String] =
    try
      val request  = HttpRequest.newBuilder(uri).timeout(JDuration.ofSeconds(5)).GET().build()
      val response = httpClient.send(request, AirGradientClient.boundedBodyHandler(AirGradientClient.MaxResponseBytes))
      if response.statusCode() != 200 then Left(s"sensor returned HTTP ${response.statusCode()}")
      else Right(response.body())
    catch
      case e: java.io.IOException      =>
        if AirGradientClient.isResponseTooLarge(e) then
          Left(s"sensor response exceeded ${AirGradientClient.MaxResponseBytes} bytes")
        else Left(AirGradientClient.describeThrowable(e))
      // a `baseUrl` that is not a URI, or names a scheme the client cannot speak, is a configuration mistake the
      // banner should show, not an exception that escapes the `Either` onto the poller's worker thread
      case e: IllegalArgumentException => Left(AirGradientClient.describeThrowable(e))
      case e: InterruptedException     =>
        // Catching InterruptedException clears the thread's interrupt status; swallowing it would stop the poller's
        // worker thread from ever learning it was asked to shut down. Restore the status before returning the error.
        Thread.currentThread().interrupt()
        Left(AirGradientClient.describeThrowable(e))

object AirGradientClient:

  /** Maximum sensor JSON payload buffered from the LAN (64 KiB) to prevent memory exhaustion by a spoofed peer. */
  private[airsensor] val MaxResponseBytes: Int = 64 * 1024

  private final class ResponseTooLargeException(limit: Int)
      extends java.io.IOException(s"sensor response exceeded $limit bytes")

  private[airsensor] def isResponseTooLarge(error: Throwable): Boolean =
    var cursor = Option(error)
    var found  = false
    while cursor.isDefined && !found do
      cursor.foreach { current =>
        current match
          case _: ResponseTooLargeException => found = true
          case _                            => ()
        cursor = Option(current.getCause).filter(_ ne current)
      }
    found

  /** Streams HTTP 200 bodies up to `maxBytes` inside `HttpClient`'s request timeout so stalled peers cannot hang after
    * sending headers, and discards non-200 bodies in O(1) memory.
    */
  private[airsensor] def boundedBodyHandler(maxBytes: Int): HttpResponse.BodyHandler[String] =
    responseInfo =>
      if responseInfo.statusCode() != 200 then HttpResponse.BodySubscribers.replacing("")
      else
        new HttpResponse.BodySubscriber[String]:
          private val result       = CompletableFuture[String]()
          private val buffer       = ByteArrayOutputStream()
          private var subscription = Option.empty[Flow.Subscription]
          private var done         = false

          override def getBody(): CompletionStage[String] = result

          override def onSubscribe(sub: Flow.Subscription): Unit =
            subscription = Some(sub)
            sub.request(Long.MaxValue)

          override def onNext(items: java.util.List[ByteBuffer]): Unit =
            if !done then
              val iter = items.iterator()
              while !done && iter.hasNext do
                val chunk = iter.next()
                val len   = chunk.remaining()
                if buffer.size().toLong + len.toLong > maxBytes.toLong then
                  done = true
                  subscription.foreach(_.cancel())
                  val _ = result.completeExceptionally(ResponseTooLargeException(maxBytes))
                else if len > 0 then
                  val bytes = new Array[Byte](len)
                  chunk.get(bytes)
                  buffer.write(bytes, 0, len)

          override def onError(throwable: Throwable): Unit =
            if !done then
              done = true
              val _ = result.completeExceptionally(throwable)

          override def onComplete(): Unit =
            if !done then
              done = true
              val _ = result.complete(buffer.toString(StandardCharsets.UTF_8))

  /** Validates `baseUrl` as a plain `http`/`https` base with a host and no userinfo/query/fragment before appending
    * `/measures/current`, preventing `?` or `#` from overriding the endpoint path.
    */
  private[airsensor] def measuresUri(baseUrl: String): Either[String, URI] =
    try
      val parsed = URI.create(baseUrl.stripSuffix("/"))
      val scheme = Option(parsed.getScheme).map(_.toLowerCase(Locale.ROOT))
      if !scheme.exists(s => s == "http" || s == "https") then Left("baseUrl must use http or https")
      else if Option(parsed.getHost).isEmpty then Left("baseUrl must specify a host")
      else if Option(parsed.getRawUserInfo).isDefined || Option(parsed.getRawQuery).isDefined ||
        Option(parsed.getRawFragment).isDefined
      then Left("baseUrl must not contain credentials, query parameters, or a fragment")
      else Right(URI.create(s"${baseUrl.stripSuffix("/")}/measures/current"))
    catch case e: IllegalArgumentException => Left(describeThrowable(e))

  /** Turns a throwable into one short line for the banner, for every failure path in this example.
    *
    * A message is what a reader can act on ("Connection refused"); the class name is the fallback, because some
    * exceptions — `SocketTimeoutException` among them — carry a null message and `s"$error"` would then print the word
    * "null" on screen. Pure, so it is safe to call from the worker thread that runs the read as well as from the render
    * thread that shows the result.
    */
  private[airsensor] def describeThrowable(error: Throwable): String =
    Option(error.getMessage).getOrElse(error.getClass.getSimpleName)

  /** `/measures/current` returns a flat object of numbers, so a full JSON parser would be more machinery than the
    * payload deserves. This reads `"name": number` pairs and ignores everything else, which is exactly enough — and it
    * keeps the example dependency-free, the same trade `examples/weather` makes for its own API.
    */
  private val NumericField = """"([A-Za-z0-9_]+)"\s*:\s*(-?\d+(?:\.\d+)?)""".r

  def numericFields(body: String): Map[String, Double] =
    NumericField.findAllMatchIn(body).map(matched => matched.group(1) -> matched.group(2).toDouble).toMap

  /** Split out from the client so the parsing is testable without a device on the network. */
  def readingFrom(body: String): Either[String, Reading] =
    val numbers                                     = numericFields(body)
    def field(name: String): Either[String, Double] = numbers.get(name).toRight(s"missing field '$name'")
    for
      co2  <- field("rco2")
      pm25 <- field("pm02")
      tvoc <- field("tvocIndex")
      temp <- field("atmp")
    yield Reading(co2, pm25, tvoc, temp)
