// A server on the JDK alone, driven by single rounds of `sbt dev` (devUpdate); the watch itself needs a terminal.
import java.net.{ServerSocket, URI}
import java.net.http.{HttpClient, HttpRequest, HttpResponse, WebSocket}
import java.util.concurrent.{CompletableFuture, CompletionStage, TimeUnit}

ThisBuild / scalaVersion := "3.9.0"

lazy val lib = project

lazy val app = project
  .dependsOn(lib)
  .enablePlugins(ScalaEeDevPlugin)
  .settings(
    // A port that is free now, so that two runs do not meet.
    devPort := { val probe = ServerSocket(0); try probe.getLocalPort finally probe.close() },
    // What the browser loads, built from a file of its own; the server reads it per request.
    devPage := Def.uncached {
      IO.copyFile((ThisBuild / baseDirectory).value / "text.txt", (ThisBuild / baseDirectory).value / "target" / "text.txt")
    },
    // Runs after the pages were reloaded.
    devCheck := Def.uncached {
      if ((ThisBuild / baseDirectory).value / "reject.txt").exists then sys.error("the check rejects this version")
    },
    Compile / run / envVars += "GREETING" -> "Hello"
  )

lazy val client = HttpClient.newHttpClient()

def page(port: Int): String =
  val request = HttpRequest.newBuilder(URI(s"http://localhost:$port/")).header("Accept", "text/html").build()
  client.send(request, HttpResponse.BodyHandlers.ofString()).body

/** What an open page is told first. */
def status(port: Int): String =
  val first = CompletableFuture[String]()
  val text  = StringBuilder()
  val socket = client.newWebSocketBuilder().buildAsync(URI(s"ws://localhost:$port/__scala-ee-dev/events"), new WebSocket.Listener {
    override def onText(socket: WebSocket, data: CharSequence, last: Boolean): CompletionStage[?] =
      text.append(data)
      if last then first.complete(text.toString)
      socket.request(1)
      null
  }).get(5, TimeUnit.SECONDS)
  try first.get(5, TimeUnit.SECONDS) finally socket.abort()

def process(port: Int): String = "pid=(\\d+)".r.findFirstMatchIn(page(port)).get.group(1)

// The checks of the script `test`.
lazy val root = project
  .in(file("."))
  .settings(
    InputKey[Unit]("expectPage") := {
      val words = complete.DefaultParsers.spaceDelimited("<words>").parsed
      val got   = page((app / devPort).value)
      words.foreach(word => if !got.contains(word) then sys.error(s"no '$word' in: $got"))
      if !got.contains("/__scala-ee-dev/client.js?v=") then sys.error(s"no script in: $got")
    },
    InputKey[Unit]("expectFailure") := {
      val words = complete.DefaultParsers.spaceDelimited("<words>").parsed
      val got   = status((app / devPort).value)
      if words.isEmpty && !got.contains("\"failure\":null") then sys.error(s"a failure: $got")
      words.foreach(word => if !got.contains(word) then sys.error(s"no '$word' in: $got"))
    },
    TaskKey[Unit]("rememberProcess") := Def.uncached(IO.write(file("process.txt"), process((app / devPort).value))),
    InputKey[Unit]("expectProcess") := {
      val same = complete.DefaultParsers.spaceDelimited("<same|other>").parsed.head == "same"
      if (IO.read(file("process.txt")) == process((app / devPort).value)) != same then sys.error(s"the server's process is ${if same then "another" else "the same"}")
    },
    TaskKey[Unit]("expectNoProcess") := Def.uncached {
      if ProcessHandle.of(IO.read(file("process.txt")).toLong).filter(_.isAlive).isPresent then sys.error("the server still runs")
    }
  )
