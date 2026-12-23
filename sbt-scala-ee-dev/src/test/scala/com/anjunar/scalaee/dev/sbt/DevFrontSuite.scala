package com.anjunar.scalaee.dev.sbt

import java.io.{BufferedInputStream, IOException}
import java.nio.charset.StandardCharsets.{ISO_8859_1, UTF_8}
import java.util.concurrent.{CompletableFuture, TimeUnit}

import scala.util.Using

class DevFrontSuite extends munit.FunSuite:

  private val start = Status("v1", None)

  private def before[A](answer: String)(test: (DevFront, Backend) => A): A =
    Using.Manager { use =>
      val backend = use(Backend.fixed(answer))
      test(use(DevFront("127.0.0.1", 0, () => Right(backend.port), start)), backend)
    }.get

  private val script = """<script src="/__scala-ee-dev/client.js?v=v1"></script>"""

  test("a page gets the script behind it, and neither a length nor a cache") {
    val page = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: 15\r\nETag: \"1\"\r\nCache-Control: max-age=60\r\n\r\n<html>Hi</html>"
    before(page) { (front, backend) =>
      val answer = Wire.page(front.localPort)
      assertEquals(answer.code, 200)
      assertEquals(answer.body, "<html>Hi</html>" + script)
      assertEquals(answer.head("Content-Length"), None)
      assertEquals(answer.head("ETag"), None)
      assertEquals(answer.head("Cache-Control"), Some("no-store"))
      val request = backend.requests.take()
      assertEquals(request("Accept-Encoding"), None, "a compressed page could not be added to")
      assertEquals(request("Host"), Some(s"localhost:${front.localPort}"), "the server sees the address of the browser")
    }
  }

  test("a page in chunks is decoded, up to its last chunk") {
    val page = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nTransfer-Encoding: chunked\r\n\r\n6;x=1\r\n<html>\r\n9\r\nHi</html>\r\n0\r\nTrailer: 1\r\n\r\n"
    before(page) { (front, _) =>
      val answer = Wire.page(front.localPort)
      assertEquals(answer.body, "<html>Hi</html>" + script)
      assertEquals(answer.head("Transfer-Encoding"), None)
    }
  }

  test("the script carries the nonce of the page's policy") {
    val page = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Security-Policy: script-src 'nonce-aB3='\r\nContent-Length: 2\r\n\r\nHi"
    before(page) { (front, _) =>
      assertEquals(Wire.page(front.localPort).body, """Hi<script src="/__scala-ee-dev/client.js?v=v1" nonce="aB3="></script>""")
    }
  }

  test("what is no page passes as it is: a part of a page, a compressed one, JSON in chunks") {
    val part = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: 2\r\n\r\nHi"
    before(part) { (front, backend) =>
      val answer = Wire.ask(front.localPort, "GET /part", "Accept" -> "text/html", "Sec-Fetch-Dest" -> "empty", "Accept-Encoding" -> "br")()
      assertEquals(answer.body, "Hi")
      assertEquals(answer.head("Content-Length"), Some("2"))
      assertEquals(backend.requests.take()("Accept-Encoding"), None, "nobody waits for the server to compress")
    }
    before("HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Encoding: gzip\r\nContent-Length: 2\r\n\r\nxx") { (front, _) =>
      assertEquals(Wire.page(front.localPort).body, "xx")
    }
    before("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nTransfer-Encoding: chunked\r\n\r\n2\r\n{}\r\n0\r\n\r\n") { (front, _) =>
      assertEquals(Wire.page(front.localPort).body, "2\r\n{}\r\n0\r\n\r\n")
    }
  }

  test("an upload arrives whole") {
    val bytes = Array.tabulate[Byte](3000000)(i => (i * 31).toByte)
    val got   = CompletableFuture[Array[Byte]]()
    Using.Manager { use =>
      val backend = use(Backend { (head, in, client) =>
        got.complete(in.readNBytes(head("Content-Length").get.toInt))
        client.getOutputStream.write("HTTP/1.1 204 No Content\r\n\r\n".getBytes(ISO_8859_1))
      })
      val front  = use(DevFront("127.0.0.1", 0, () => Right(backend.port), start))
      val answer = Wire.ask(front.localPort, "POST /upload", "Content-Length" -> bytes.length.toString)(bytes)
      assertEquals(answer.code, 204)
      assert(java.util.Arrays.equals(got.get(5, TimeUnit.SECONDS), bytes))
    }.get
  }

  test("the refusal of an upload arrives, though the server did not read it") {
    before("HTTP/1.1 413 Content Too Large\r\nContent-Length: 3\r\n\r\nBig") { (front, _) =>
      val bytes  = new Array[Byte](3000000)
      val answer = Wire.ask(front.localPort, "POST /upload", "Content-Length" -> bytes.length.toString)(bytes)
      assertEquals(answer.code, 413)
      assertEquals(answer.body, "Big")
    }
  }

  test("a server that breaks off is told of, whatever is left of its answer") {
    Using.Manager { use =>
      val backend = use(Backend((_, _, client) => client.getOutputStream.write("HTTP/1.1 413 Content Too Large\r\nContent-Length: 3\r\n\r\nBig".getBytes(ISO_8859_1))))
      val front   = use(DevFront("127.0.0.1", 0, () => Right(backend.port), start))
      val bytes   = new Array[Byte](3000000)
      val answer  = Wire.ask(front.localPort, "POST /upload", "Content-Length" -> bytes.length.toString)(bytes)
      assert(Set(413, 503)(answer.code), answer.toString)
    }.get
  }

  test("a connection that changes its protocol passes both ways") {
    Using.Manager { use =>
      val backend = use(Backend { (_, in, client) =>
        val out = client.getOutputStream
        out.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: echo\r\nConnection: Upgrade\r\n\r\n".getBytes(ISO_8859_1))
        var c = in.read()
        while c >= 0 do
          out.write(c)
          c = in.read()
      })
      val front  = use(DevFront("127.0.0.1", 0, () => Right(backend.port), start))
      val socket = use(Wire.connect(front.localPort))
      val in     = BufferedInputStream(socket.getInputStream)
      Head("GET /echo HTTP/1.1", Vector("Host" -> "localhost", "Connection" -> "Upgrade", "Upgrade" -> "echo")).write(socket.getOutputStream)
      assertEquals(Head.read(in).map(_.start), Some("HTTP/1.1 101 Switching Protocols"))
      Seq("one", "two").foreach { word =>
        socket.getOutputStream.write(word.getBytes(UTF_8))
        assertEquals(String(in.readNBytes(3), UTF_8), word)
      }
    }.get
  }

  test("a request waits for a server that starts") {
    Using.Manager { use =>
      val backend = use(Backend.fixed("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nHi"))
      val target  = CompletableFuture[Either[Failure, Int]]()
      val front   = use(DevFront("127.0.0.1", 0, () => target.get(), start))
      val answer  = CompletableFuture.supplyAsync(() => Wire.ask(front.localPort, "GET /")())
      Thread.sleep(300)
      assert(!answer.isDone)
      target.complete(Right(backend.port))
      assertEquals(answer.get(5, TimeUnit.SECONDS).body, "Hi")
    }.get
  }

  test("without a server a page shows why, and a program is told") {
    Using.resource(DevFront("127.0.0.1", 0, () => Left(Failure("It ended <1>", "a & b")), start)) { front =>
      val page = Wire.page(front.localPort)
      assertEquals(page.code, 503)
      assert(page.body.contains("<h1>It ended &lt;1></h1><pre>a &amp; b</pre>"), page.body)
      assert(page.body.contains(script), page.body)
      val data = Wire.ask(front.localPort, "GET /service/tasks", "Accept" -> "application/json")()
      assertEquals(data.code -> data.body, 503 -> "It ended <1>\na & b")
    }
  }

  test("only the pages of this address read what the build says") {
    Using.resource(DevFront("127.0.0.1", 0, () => Left(Failure("", "")), start)) { front =>
      val port = front.localPort
      def events(host: String, origin: String) =
        Using.resource(Wire.connect(port)) { socket =>
          Head("GET /__scala-ee-dev/events HTTP/1.1", Vector("Host" -> host, "Origin" -> origin, "Upgrade" -> "websocket", "Sec-WebSocket-Key" -> "dGhlIHNhbXBsZSBub25jZQ=="))
            .write(socket.getOutputStream)
          Head.read(BufferedInputStream(socket.getInputStream)).get
        }
      val own = events(s"localhost:$port", s"http://localhost:$port")
      assertEquals(own.start, "HTTP/1.1 101 Switching Protocols")
      assertEquals(own("Sec-WebSocket-Accept"), Some("s3pPLMBiTxaQ9kYGzzhZRbK+xOo="), "the example of RFC 6455")
      assertEquals(events(s"localhost:$port", "https://example.org").start, "HTTP/1.1 403 Forbidden")
      assertEquals(events(s"example.org:$port", s"http://example.org:$port").start, "HTTP/1.1 403 Forbidden", "a name that leads here")
      assertEquals(Wire.ask(port, "GET /__scala-ee-dev/client.js?v=v1")().code, 200)
      assertEquals(Wire.ask(port, "GET /__scala-ee-dev/other")().code, 404)
    }
  }

  test("an open page hears of every version and failure, long ones too, and of the end") {
    val front = DevFront("127.0.0.1", 0, () => Left(Failure("", "")), start)
    Using.resource(Wire.connect(front.localPort)) { socket =>
      val in = BufferedInputStream(socket.getInputStream)
      Head("GET /__scala-ee-dev/events HTTP/1.1", Vector("Host" -> s"localhost:${front.localPort}", "Upgrade" -> "websocket", "Sec-WebSocket-Key" -> "a"))
        .write(socket.getOutputStream)
      Head.read(in)
      assertEquals(frame(in), """{"version":"v1","failure":null}""")
      front.publish(Status("v2", None))
      assertEquals(frame(in), """{"version":"v2","failure":null}""")
      Seq(300, 70000).foreach { length =>
        val failed = Status("v2", Some(Failure("Größe", "\"x\"\n\u001b" + "y" * length)))
        front.publish(failed)
        assertEquals(frame(in), failed.json)
      }
      front.close()
      assertEquals(in.read(), -1)
    }
  }

  test("a status is JSON whatever the compiler says") {
    assertEquals(Status("1", Some(Failure("ü", "a\"\\\n\t"))).json, """{"version":"1","failure":{"title":"\u00fc","text":"a\"\\\n\u0009"}}""")
  }

  test("a port that is taken is named") {
    Using.resource(DevFront("127.0.0.1", 0, () => Left(Failure("", "")), start)) { front =>
      val error = intercept[IOException](DevFront("127.0.0.1", front.localPort, () => Left(Failure("", "")), start))
      assert(error.getMessage.contains(s"127.0.0.1:${front.localPort}") && error.getMessage.contains("devPort"), error.getMessage)
    }
  }

  /** The text of the next frame (RFC 6455, 5.2). */
  private def frame(in: BufferedInputStream): String =
    assertEquals(in.read(), 0x81)
    val length = in.read() match
      case 126   => java.nio.ByteBuffer.wrap(in.readNBytes(2)).getShort & 0xffff
      case 127   => java.nio.ByteBuffer.wrap(in.readNBytes(8)).getLong.toInt
      case short => short
    String(in.readNBytes(length), UTF_8)
