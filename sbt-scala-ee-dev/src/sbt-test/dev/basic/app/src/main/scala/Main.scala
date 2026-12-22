import com.sun.net.httpserver.HttpServer
import java.net.{InetAddress, InetSocketAddress}
import java.nio.file.{Files, Path}

object Main:
  def main(args: Array[String]): Unit =
    val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress, sys.env("PORT").toInt), 50)
    server.createContext("/", exchange =>
      val text = Files.readString(Path.of("target", "text.txt")).trim
      val page = s"<p>${sys.env("GREETING")} ${Words.name}, $text</p>pid=${ProcessHandle.current.pid}".getBytes("UTF-8")
      exchange.getResponseHeaders.add("Content-Type", "text/html")
      exchange.sendResponseHeaders(200, page.length)
      exchange.getResponseBody.write(page)
      exchange.close()
    )
    server.start()
