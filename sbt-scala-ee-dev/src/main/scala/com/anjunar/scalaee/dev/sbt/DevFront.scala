package com.anjunar.scalaee.dev.sbt

import java.io.{BufferedInputStream, IOException, InputStream, OutputStream}
import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.{ConcurrentHashMap, LinkedBlockingQueue, TimeUnit}

import scala.jdk.CollectionConverters.*
import scala.util.Using
import scala.util.control.NonFatal

/** What the browser talks to while `sbt dev` runs: it hands every request to the application's server, which listens on
  * a port of its own, and adds one script to each page. While that server starts again, requests wait here, so that no
  * reload meets a closed port.
  *
  * Each connection carries one request, on a thread of its own. The body of a request and of a response pass as they are,
  * so that uploads, server-sent events and WebSocket connections work; only a page is decoded, to add the script behind
  * it. Two header fields change: `Connection`, and `Cache-Control`, which becomes `no-store`, because a program that is
  * linked again keeps its address.
  *
  * @param server
  *   the port of the application's server, waiting for one that starts; or why there is none
  */
private[sbt] final class DevFront(host: String, port: Int, server: () => Either[Failure, Int], first: Status) extends AutoCloseable:

  import DevFront.*

  private val socket    = open(host, port)
  private val clients   = ConcurrentHashMap.newKeySet[Socket]()
  private val listeners = ConcurrentHashMap.newKeySet[LinkedBlockingQueue[Status]]()

  @volatile private var status = first

  thread("scala-ee-dev-front") {
    try
      while true do
        val client = socket.accept()
        thread("scala-ee-dev-request")(serve(client))
    catch case _: IOException => () // closed
  }

  /** The address to open in the browser. */
  def address: String = s"http://${if InetAddress.getByName(host).isLoopbackAddress then "localhost" else host}:$localPort"

  def localPort: Int = socket.getLocalPort

  /** Tells every open page. */
  def publish(next: Status): Unit =
    status = next
    listeners.asScala.foreach(_.offer(next))

  /** Ends the open connections too: a page that listens asks again, and finds the next `sbt dev` that way. */
  override def close(): Unit =
    socket.close()
    clients.asScala.foreach(_.close())

  private def serve(client: Socket): Unit =
    clients.add(client)
    if socket.isClosed then client.close()
    try
      Using.resource(client) { _ =>
        client.setTcpNoDelay(true)
        val in = BufferedInputStream(client.getInputStream)
        Head.read(in).foreach { request =>
          val path = request.start.split(' ').lift(1).getOrElse("/")
          if path.startsWith(Prefix) then own(request, path, in, client.getOutputStream)
          else forward(request, in, client)
        }
      }
    catch case NonFatal(_) => () // the browser or the server left; there is nobody to tell
    finally clients.remove(client)

  // The front's own two addresses.

  private def own(request: Head, path: String, in: InputStream, out: OutputStream): Unit =
    // A page of another site may open a WebSocket here, and a name of its own may lead to this computer. Neither gets to
    // read the sources a compiler message quotes.
    val asked  = request("Host").getOrElse("")
    val origin = request("Origin").forall(o => o.dropWhile(_ != '/').stripPrefix("//").equalsIgnoreCase(asked))
    if !origin || !local(asked) then answer(out, "403 Forbidden", "text/plain; charset=UTF-8", "This address serves the pages of sbt dev only.")
    else if path.startsWith(Prefix + "client.js") then answer(out, "200 OK", "text/javascript; charset=UTF-8", script)
    else if path.startsWith(Prefix + "events") && request.names("Upgrade", "websocket") then events(request, in, out)
    else answer(out, "404 Not Found", "text/plain; charset=UTF-8", "Not found")

  private def local(asked: String): Boolean =
    val name = asked.replaceFirst(":\\d+$", "").toLowerCase
    name == "localhost" || name.endsWith(".localhost") || name == host.toLowerCase ||
    name.startsWith("[") || name.matches("\\d{1,3}(\\.\\d{1,3}){3}")

  /** A WebSocket (RFC 6455) that only sends: one text frame per status. Not server-sent events, of which a browser keeps
    * six per address, for all tabs together.
    */
  private def events(request: Head, in: InputStream, out: OutputStream): Unit =
    val key    = request("Sec-WebSocket-Key").getOrElse("")
    val accept = Base64.getEncoder.encodeToString(MessageDigest.getInstance("SHA-1").digest((key + WebSocketId).getBytes(ISO_8859_1)))
    Head("HTTP/1.1 101 Switching Protocols", Vector("Upgrade" -> "websocket", "Connection" -> "Upgrade", "Sec-WebSocket-Accept" -> accept)).write(out)
    val queue = LinkedBlockingQueue[Status]()
    val me    = Thread.currentThread
    // What the page sends is its leave: the stream ends, or a close frame comes.
    thread("scala-ee-dev-leave") {
      try in.read()
      catch case _: IOException => ()
      me.interrupt()
    }
    listeners.add(queue)
    try
      frame(out, 0x81, status.json)
      while true do
        Option(queue.poll(20, TimeUnit.SECONDS)) match
          case Some(next) => frame(out, 0x81, next.json)
          case None       => frame(out, 0x89, "") // a ping finds out about a page that is gone
    catch case _: InterruptedException => ()
    finally listeners.remove(queue)

  private def frame(out: OutputStream, first: Int, text: String): Unit =
    val bytes  = text.getBytes(UTF_8)
    val length =
      if bytes.length < 126 then Array(bytes.length.toByte)
      else if bytes.length < 65536 then Array(126.toByte, (bytes.length >> 8).toByte, bytes.length.toByte)
      else 127.toByte +: java.nio.ByteBuffer.allocate(8).putLong(bytes.length.toLong).array
    out.write(first.toByte +: (length ++ bytes))
    out.flush()

  // The application.

  private def forward(request: Head, in: InputStream, client: Socket): Unit =
    val out  = client.getOutputStream
    val page = isPage(request)
    server() match
      case Left(failure) => unavailable(out, page, failure)
      case Right(to)     =>
        // The version before the request: a page that is answered while the next version starts is an older one.
        val version  = status.version
        val upstream = new Socket
        val reached  = try { upstream.connect(InetSocketAddress(InetAddress.getLoopbackAddress, to), 5000); true }
        catch case _: IOException => false
        if !reached then unavailable(out, page, Failure("The server does not answer", s"Nothing listens on port $to."))
        else
          Using.resource(upstream) { _ =>
            upstream.setTcpNoDelay(true)
            val upgrade = request("Upgrade").isDefined
            val sent    =
              if upgrade then request
              // Nothing compressed: a page gets a script, and the rest is not worth the server's time on this computer.
              else if page then request.without("Accept-Encoding", "If-None-Match", "If-Modified-Since").set("Connection", "close")
              else request.without("Accept-Encoding").set("Connection", "close")
            sent.write(upstream.getOutputStream)
            val body = thread("scala-ee-dev-body")(sendBody(in, upstream, upgrade))
            // A server that closes with a part of the request unread resets the connection: what came of its answer counts.
            try respond(BufferedInputStream(upstream.getInputStream), out, page, version)
            catch case _: IOException => ()
            // The answer ends before the connection does: closing with a part of the request unread would take it back.
            client.shutdownOutput()
            body.join(java.time.Duration.ofSeconds(1))
          }

  /** Passes the request's body on, and reads what the server did not want until the browser leaves. */
  private def sendBody(in: InputStream, upstream: Socket, upgrade: Boolean): Unit =
    val buffer = new Array[Byte](32 * 1024)
    var wanted = true
    try
      var n = in.read(buffer)
      while n >= 0 do
        if wanted then
          try upstream.getOutputStream.write(buffer, 0, n)
          catch case _: IOException => wanted = false
        n = in.read(buffer)
      if upgrade then upstream.close()
    catch case _: IOException => ()

  private def respond(from: InputStream, out: OutputStream, page: Boolean, version: String): Unit =
    val answered = try Head.read(from) catch case _: IOException => None // reset, and Windows forgets then what had come
    answered match
      case None       => unavailable(out, page, Failure("The server gave no answer", "It closed the connection. Its output is in the terminal."))
      case Some(head) =>
        val code = head.start.split(' ').lift(1).flatMap(_.toIntOption).getOrElse(0)
        if code == 101 then
          head.write(out)
          pass(from, out)
        else if code >= 100 && code < 200 then
          head.write(out)
          respond(from, out, page, version)
        else
          val html  = head("Content-Type").exists(_.trim.toLowerCase.startsWith("text/html"))
          val plain = head("Content-Encoding").forall(_.equalsIgnoreCase("identity"))
          if page && html && plain && code != 204 && code != 304 then
            // Without a length: the end of the connection ends the body, so that a page the server streams stays a stream.
            head
              .without("Content-Length", "Transfer-Encoding", "Trailer", "ETag", "Last-Modified")
              .set("Cache-Control", "no-store")
              .set("Connection", "close")
              .write(out)
            pass(Body.of(head, from), out)
            out.write(tag(version, head).getBytes(UTF_8))
            out.flush()
          else
            head.set("Cache-Control", "no-store").set("Connection", "close").write(out)
            pass(from, out)

  /** The script's element, with the nonce of the page's policy if that asks for one. */
  private def tag(version: String, head: Head): String =
    val policy = head("Content-Security-Policy").getOrElse("")
    val nonce  = "'nonce-([^']+)'".r.findFirstMatchIn(policy).fold("")(found => s""" nonce="${found.group(1)}"""")
    s"""<script src="${Prefix}client.js?v=$version"$nonce></script>"""

  private def unavailable(out: OutputStream, page: Boolean, failure: Failure): Unit =
    if page then
      // The page shows the failure of the last build itself; one the build does not know of stands in it as text.
      val text = if status.failure.isDefined then "" else s"<h1>${escape(failure.title)}</h1><pre>${escape(failure.text)}</pre>"
      answer(
        out,
        "503 Service Unavailable",
        "text/html; charset=UTF-8",
        s"""<!doctype html><html lang="en"><meta charset="utf-8"><title>sbt dev</title>$text<script src="${Prefix}client.js?v=${status.version}"></script></html>"""
      )
    else answer(out, "503 Service Unavailable", "text/plain; charset=UTF-8", s"${failure.title}\n${failure.text}")

  private def answer(out: OutputStream, status: String, kind: String, text: String): Unit =
    val bytes = text.getBytes(UTF_8)
    Head(
      s"HTTP/1.1 $status",
      Vector("Content-Type" -> kind, "Content-Length" -> bytes.length.toString, "Cache-Control" -> "no-store", "Connection" -> "close")
    ).write(out)
    out.write(bytes)
    out.flush()

  /** Passes on each part as it comes. */
  private def pass(from: InputStream, to: OutputStream): Unit =
    val buffer = new Array[Byte](32 * 1024)
    var n      = from.read(buffer)
    while n >= 0 do
      to.write(buffer, 0, n)
      to.flush()
      n = from.read(buffer)

private[sbt] object DevFront:

  final val Prefix = "/__scala-ee-dev/"

  private final val WebSocketId = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

  private val script: String =
    Using.resource(getClass.getResourceAsStream("client.js"))(in => String(in.readAllBytes(), UTF_8))

  /** Not a virtual thread: on Windows, one that writes to a socket another one reads from is not always woken again (JDK 25),
    * and an upload stood still. A browser has six connections, and one more for each tab.
    */
  private def thread(name: String)(body: => Unit): Thread = Thread.ofPlatform().daemon().name(name).start(() => body)

  private def open(host: String, port: Int): ServerSocket =
    val socket = new ServerSocket
    try
      socket.setReuseAddress(!scala.util.Properties.isWin)
      socket.bind(InetSocketAddress(host, port))
      socket
    catch
      case e: IOException =>
        socket.close()
        throw IOException(s"sbt dev cannot listen on $host:$port (${e.getMessage}): another program does, or another sbt dev. devPort sets the port.", e)

  /** Whether the browser asks for a document to show, and not for a part of one. */
  private def isPage(request: Head): Boolean =
    request.start.startsWith("GET ") &&
      request("Sec-Fetch-Dest").fold(request("Accept").exists(_.contains("text/html")))(_ == "document")

  private def escape(text: String): String = text.replace("&", "&amp;").replace("<", "&lt;")
