package com.anjunar.scalaee.dev.sbt

import java.io.{BufferedInputStream, IOException, InputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.util.concurrent.LinkedBlockingQueue

import scala.util.Using

/** HTTP over plain sockets, so that a test sees the bytes and not what a client makes of them. */
object Wire:

  final case class Answer(head: Head, body: String):
    def code: Int = head.start.split(' ')(1).toInt

  /** Sends a request and reads the answer to the end of the connection. */
  def ask(port: Int, start: String, fields: (String, String)*)(body: Array[Byte] = Array.emptyByteArray): Answer =
    Using.resource(connect(port)) { socket =>
      Head(start + " HTTP/1.1", ("Host" -> s"localhost:$port") +: fields.toVector).write(socket.getOutputStream)
      socket.getOutputStream.write(body)
      val in   = BufferedInputStream(socket.getInputStream)
      val head = Head.read(in).getOrElse(throw IOException("no answer"))
      Answer(head, String(in.readAllBytes(), UTF_8))
    }

  /** Asks for a page as a browser does. */
  def page(port: Int, path: String = "/"): Answer =
    ask(port, s"GET $path", "Accept" -> "text/html,*/*", "Accept-Encoding" -> "gzip", "Sec-Fetch-Dest" -> "document")()

  def connect(port: Int): Socket =
    val socket = Socket(InetAddress.getLoopbackAddress, port)
    socket.setSoTimeout(20000)
    socket

/** A server that answers every connection with `answer`, byte for byte, and keeps the requests it got. */
final class Backend(answer: (Head, InputStream, Socket) => Unit) extends AutoCloseable:

  private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress)
  val requests       = LinkedBlockingQueue[Head]()

  val port: Int = socket.getLocalPort

  Thread.ofVirtual().start { () =>
    try
      while true do
        val client = socket.accept()
        Thread.ofVirtual().start { () =>
          Using.resource(client) { _ =>
            val in = BufferedInputStream(client.getInputStream)
            Head.read(in).foreach { head =>
              requests.add(head)
              answer(head, in, client)
            }
          }
        }
    catch case _: IOException => ()
  }

  override def close(): Unit = socket.close()

object Backend:

  /** Answers with the same bytes whatever the request is. */
  def fixed(answer: String): Backend = Backend { (_, _, client) =>
    client.getOutputStream.write(answer.getBytes(ISO_8859_1))
    client.getOutputStream.flush()
  }
