package com.anjunar.scalaee.dev.sbt

import java.net.{InetAddress, ServerSocket}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}

import scala.util.Using

/** The application of [[DevSessionSuite]]: answers every request with its file's content as it was at the start, and its
  * own process id. The content `end` lets it end at once, `leave` after the first answer.
  */
object TestServer:
  def main(args: Array[String]): Unit =
    val text = Files.readString(Path.of(args(0)))
    println(s"TestServer: $text")
    if text == "end" then sys.exit(3)
    println(s"Open http://localhost:${sys.env("PORT")}/")
    Using.resource(ServerSocket(sys.env("PORT").toInt, 50, InetAddress.getLoopbackAddress)) { socket =>
      while true do
        Using.resource(socket.accept()) { client =>
          if Head.read(client.getInputStream).isDefined then
            val body = s"$text ${ProcessHandle.current.pid}"
            client.getOutputStream.write(s"HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".getBytes(UTF_8))
            if text == "leave" then
              client.shutdownOutput()
              sys.exit(4)
        }
    }
