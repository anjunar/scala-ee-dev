package com.anjunar.scalaee.dev.sbt

import java.io.File
import java.nio.file.{Files, Path}
import java.util.concurrent.ConcurrentLinkedQueue

import scala.jdk.CollectionConverters.*

class DevSessionSuite extends munit.FunSuite:

  override val munitTimeout = scala.concurrent.duration.Duration(90, "s")

  private final class Fixture extends AutoCloseable:
    val content: Path = Files.createTempFile("content", ".txt")
    val printed       = ConcurrentLinkedQueue[String]()
    val session       = DevSession("127.0.0.1", 0, "PORT", line => printed.add(line))
    private val port  = session.address.split(':').last.toInt

    /** A round of `sbt dev` after the file was written. */
    def update(text: String): Either[Failure, Boolean] =
      Files.writeString(content, text)
      session.update(server)

    def server: DevServer =
      val java = File(sys.props("java.home"), "bin/java").getPath
      // Where the classes come from, whatever loader sbt gave them: the tests, the plug-in, the two Scala libraries.
      val classpath = Seq(TestServer.getClass, classOf[Head], classOf[Option[?]], classOf[deriving.Mirror])
        .map(c => File(c.getProtectionDomain.getCodeSource.getLocation.toURI).getAbsolutePath)
        .distinct
      DevServer(
        Seq(java, "-cp", classpath.mkString(File.pathSeparator), "com.anjunar.scalaee.dev.sbt.TestServer", content.toString),
        content.getParent.toFile,
        files = Seq(content.toFile)
      )

    /** What the server says and its process. */
    def ask(): (String, ProcessHandle) =
      val answer = Wire.ask(port, "GET /")()
      assertEquals(answer.code, 200, answer.body)
      val Array(text, pid) = answer.body.split(' '): @unchecked
      text -> ProcessHandle.of(pid.toLong).orElseThrow()

    def page(): Wire.Answer = Wire.page(port)

    override def close(): Unit =
      session.close()
      Files.deleteIfExists(content)

  private val fixture = FunFixture[Fixture](_ => Fixture(), _.close())

  fixture.test("the server starts again when its files change, and only then") { f =>
    assertEquals(f.update("one"), Right(true))
    val (one, first) = f.ask()
    assertEquals(one, "one")
    assertEquals(f.update("one"), Right(false))
    assertEquals(f.ask()._2, first)
    assertEquals(f.update("two"), Right(true))
    val (two, second) = f.ask()
    assertEquals(two, "two")
    assertNotEquals(second, first)
    assert(!first.isAlive, "the server before has ended")
    assert(f.printed.asScala.toSeq.contains("TestServer: two"), "its output is printed")
    assertEquals(f.printed.asScala.toSet.filter(_.startsWith("Open")), Set(s"Open ${f.session.address}/"), "with the address to open")
    f.session.close()
    assert(!second.isAlive, "it ends with the session")
  }

  fixture.test("a build that fails leaves the version before in place") { f =>
    f.update("one")
    val before = f.ask()
    f.session.failed(Failure("The compiler found an error", "x"))
    assertEquals(f.ask(), before)
    assertEquals(f.update("one"), Right(false), "the change was taken back")
    assertEquals(f.ask(), before)
  }

  fixture.test("a first build that fails shows itself") { f =>
    f.session.failed(Failure("The compiler found an error", "x"))
    assertEquals(f.page().code, 503)
    assertEquals(f.update("one"), Right(true))
    assertEquals(f.ask()._1, "one")
  }

  fixture.test("a server that ends while it starts says why") { f =>
    val failure = f.update("end").swap.toOption.get
    assertEquals(failure.title, "The server ended while it started (exit code 3)")
    assert(failure.text.contains("TestServer: end"), failure.text)
    assertEquals(f.page().code, 503)
    assertEquals(f.update("one"), Right(true))
    assertEquals(f.ask()._1, "one")
  }

  fixture.test("a server that ends later is started by the next change, whatever it is") { f =>
    f.update("leave")
    val (_, process) = f.ask()
    process.onExit().get()
    val until = System.nanoTime() + 5000000000L
    while f.page().code != 503 && System.nanoTime() < until do Thread.sleep(50)
    assertEquals(f.page().code, 503)
    assert(f.printed.asScala.exists(_.contains("exit code 4")), f.printed.toString)
    assertEquals(f.session.update(f.server), Right(true))
  }
