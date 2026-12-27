package io.worxbend.tui.examples.weather

import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.time.Duration as JDuration
import java.util.concurrent.{CompletableFuture, CompletionStage, Flow}

enum WeatherError:
  case CityNotFound(query: String)
  case NetworkFailure(reason: String)
  case UnexpectedResponse(reason: String)

object WeatherError:
  def describe(error: WeatherError): String = error match
    case CityNotFound(query)     => s"no city found matching \"$query\""
    case NetworkFailure(reason)  => s"network error: $reason"
    case UnexpectedResponse(why) => s"unexpected response: $why"

final case class WeatherReport(
    city: String,
    country: String,
    temperatureC: Double,
    humidityPercent: Double,
    windKph: Double,
    isDay: Boolean,
    conditionCode: Int,
):
  def condition: String = WmoCode.describe(conditionCode)

private final case class Location(name: String, country: String, latitude: Double, longitude: Double)

/** Looks up current conditions for a city name. */
trait WeatherClient:
  def fetch(city: String): Either[WeatherError, WeatherReport]

/** Talks to the free, key-less Open-Meteo APIs (https://open-meteo.com/): geocodes the city name, then pulls current
  * conditions for that location. Two plain HTTP GETs and a handful of JSON fields — the shape most public weather APIs
  * share.
  */
final class OpenMeteoClient(
    httpClient: HttpClient = HttpClient
      .newBuilder()
      .connectTimeout(JDuration.ofSeconds(5))
      .followRedirects(HttpClient.Redirect.NEVER)
      .build()
) extends WeatherClient:

  def fetch(city: String): Either[WeatherError, WeatherReport] =
    for
      location <- geocode(city)
      report   <- currentConditions(location)
    yield report

  private def geocode(city: String): Either[WeatherError, Location] =
    val url =
      s"https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&format=json&name=${encode(city)}"
    for
      body   <- get(url)
      json   <- Json.parse(body).left.map(WeatherError.UnexpectedResponse.apply)
      result <- json
        .field("results")
        .flatMap(_.asArray)
        .flatMap(_.headOption)
        .toRight(WeatherError.CityNotFound(city))
      name   <- required(result, "name")(_.asString, "missing name")
      lat    <- required(result, "latitude")(_.asDouble, "missing latitude")
      lon    <- required(result, "longitude")(_.asDouble, "missing longitude")
      country = result.field("country").flatMap(_.asString).getOrElse("")
    yield Location(name, country, lat, lon)

  private def currentConditions(location: Location): Either[WeatherError, WeatherReport] =
    val url =
      s"https://api.open-meteo.com/v1/forecast?latitude=${location.latitude}&longitude=${location.longitude}" +
        "&current=temperature_2m,relative_humidity_2m,wind_speed_10m,weather_code,is_day&timezone=auto"
    for
      body        <- get(url)
      json        <- Json.parse(body).left.map(WeatherError.UnexpectedResponse.apply)
      current     <- json.field("current").toRight(WeatherError.UnexpectedResponse("missing current conditions"))
      temperature <- required(current, "temperature_2m")(_.asDouble, "missing temperature")
      humidity    <- required(current, "relative_humidity_2m")(_.asDouble, "missing humidity")
      wind        <- required(current, "wind_speed_10m")(_.asDouble, "missing wind speed")
      code        <- required(current, "weather_code")(_.asInt, "missing weather code")
      isDay = current.field("is_day").flatMap(_.asInt).forall(_ != 0)
    yield WeatherReport(location.name, location.country, temperature, humidity, wind, isDay, code)

  // Near-identical to `AirGradientClient.fetch` in examples/airsensor, on purpose: every example has to read end to
  // end on its own, so a shared "http" helper module would cost more than the twelve lines it saved. The only
  // differences that mean anything are the timeout (8s here for a public API over the internet, 5s there for a device
  // on the LAN) and the error type each one returns.
  private def get(url: String): Either[WeatherError, String] =
    try
      val request  = HttpRequest.newBuilder(URI.create(url)).timeout(JDuration.ofSeconds(8)).GET().build()
      val response = httpClient.send(request, OpenMeteoClient.boundedBodyHandler(OpenMeteoClient.MaxResponseBytes))
      if response.statusCode() != 200 then Left(WeatherError.NetworkFailure(s"HTTP ${response.statusCode()}"))
      else Right(response.body())
    catch
      case e: java.io.IOException  =>
        if OpenMeteoClient.isResponseTooLarge(e) then
          Left(WeatherError.UnexpectedResponse(s"response exceeded ${OpenMeteoClient.MaxResponseBytes} bytes"))
        else Left(WeatherError.NetworkFailure(describeException(e)))
      case e: InterruptedException =>
        // Catching InterruptedException clears the thread's interrupt status; swallowing it would stop the worker
        // thread from ever learning it was asked to shut down. Restore the status before returning the error.
        Thread.currentThread().interrupt()
        Left(WeatherError.NetworkFailure(describeException(e)))

  private def encode(value: String): String = java.net.URLEncoder.encode(value, "UTF-8")

  private def required[A](json: Json, name: String)(pick: Json => Option[A], missing: String): Either[WeatherError, A] =
    json.field(name).flatMap(pick).toRight(WeatherError.UnexpectedResponse(missing))

  private def describeException(e: Throwable): String = Option(e.getMessage).getOrElse(e.getClass.getSimpleName)

object OpenMeteoClient:

  /** Maximum weather API JSON payload buffered into heap (256 KiB). */
  private[weather] val MaxResponseBytes: Int = 256 * 1024

  private final class ResponseTooLargeException(limit: Int)
      extends java.io.IOException(s"response exceeded $limit bytes")

  private[weather] def isResponseTooLarge(error: Throwable): Boolean =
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
  private[weather] def boundedBodyHandler(maxBytes: Int): HttpResponse.BodyHandler[String] =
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

/** WMO weather-interpretation codes, as used by Open-Meteo's `weather_code` field. */
object WmoCode:
  private val descriptions: Map[Int, String] = Map(
    0  -> "Clear sky",
    1  -> "Mainly clear",
    2  -> "Partly cloudy",
    3  -> "Overcast",
    45 -> "Fog",
    48 -> "Depositing rime fog",
    51 -> "Light drizzle",
    53 -> "Moderate drizzle",
    55 -> "Dense drizzle",
    56 -> "Light freezing drizzle",
    57 -> "Dense freezing drizzle",
    61 -> "Slight rain",
    63 -> "Moderate rain",
    65 -> "Heavy rain",
    66 -> "Light freezing rain",
    67 -> "Heavy freezing rain",
    71 -> "Slight snow fall",
    73 -> "Moderate snow fall",
    75 -> "Heavy snow fall",
    77 -> "Snow grains",
    80 -> "Slight rain showers",
    81 -> "Moderate rain showers",
    82 -> "Violent rain showers",
    85 -> "Slight snow showers",
    86 -> "Heavy snow showers",
    95 -> "Thunderstorm",
    96 -> "Thunderstorm with slight hail",
    99 -> "Thunderstorm with heavy hail",
  )

  def describe(code: Int): String = descriptions.getOrElse(code, s"Unknown conditions (code $code)")
