package com.anjunar.scalaee.dev.sbt

import java.io.{ByteArrayInputStream, File}
import java.nio.file.Files
import java.util.zip.GZIPInputStream

import scala.collection.mutable

import sbt.io.IO

class BundleSuite extends munit.FunSuite:

  /** Stands for esbuild and Brotli: marks what it made, a tenth of the size, and counts. */
  private final class Marker(val id: String) extends Bundle.Tool:
    val made = mutable.Buffer.empty[String]
    def run(files: Seq[(File, File)]): Unit = files.foreach { (from, to) =>
      val text = IO.read(from)
      made += text.take(9)
      IO.write(to, s"$id:${text.take(text.length / 10)}")
    }

  private final class Place(base: File):
    val directory = File(base, "bundle")
    val minify    = Marker("min")
    val brotli    = Marker("br")

    def source(name: String, text: String): File =
      val file = File(File(base, "sources"), name)
      IO.write(file, text)
      file

    def write(program: Seq[(String, File)], assets: (String, File)*): BundleReport =
      Bundle(File(base, "work"), Some(minify), brotli).write(program, assets, directory)

    def paths: Seq[String]         = Bundle.below(directory).map(_._1)
    def text(path: String): String = IO.read(File(directory, path))
    def time(path: String): Long   = File(directory, path).lastModified
    def age(path: String): Unit    = assert(File(directory, path).setLastModified(1000000000000L))

  private val place = FunFixture[Place](_ => Place(IO.createTemporaryDirectory), p => IO.delete(p.directory.getParentFile))

  private def long(word: String): String = word * 1000

  place.test("the program is minified, what lies beside it is not, and texts are compressed ahead") { p =>
    val report = p.write(
      Seq("js/main.js" -> p.source("main.js", long("program ")), "js/main.wasm" -> p.source("main.wasm", long("wasm "))),
      "index.html" -> p.source("index.html", long("page ")),
      "logo.png" -> p.source("logo.png", long("png ")),
      "small.txt" -> p.source("small.txt", "small")
    )
    assertEquals(p.paths, Seq("index.html", "index.html.br", "index.html.gz", "js/main.js", "js/main.js.br", "js/main.js.gz", "js/main.wasm",
      "js/main.wasm.br", "js/main.wasm.gz", "logo.png", "small.txt"))
    assertEquals(p.text("js/main.js"), "min:" + long("program ").take(800))
    assertEquals(p.text("js/main.js.br"), "br:" + ("min:" + long("program ").take(800)).take(80))
    val gz = GZIPInputStream(ByteArrayInputStream(Files.readAllBytes(File(p.directory, "index.html.gz").toPath))).readAllBytes
    assertEquals(String(gz), long("page "))
    // The program alone counts, not the files beside it.
    assertEquals(report.files.map(f => (f.path, f.size, f.brotli)), Seq(("js/main.wasm", 5000L, 503L), ("js/main.js", 804L, 83L)))
    assertEquals(report.total.brotli, 586L)
    assertEquals(report.lines.map(_.trim), Seq(
      "kB             minified       gzip     Brotli",
      "js/main.wasm        5.0        0.1        0.5",
      "js/main.js          0.8        0.0        0.1",
      "together            5.8        0.1        0.6"
    ))
  }

  place.test("what did not change is neither made again nor written again") { p =>
    val sources = Seq("a.js" -> p.source("a.js", long("first ")), "b.js" -> p.source("b.js", long("second ")))
    p.write(sources)
    Seq("a.js", "a.js.br", "a.js.gz", "b.js", "b.js.br", "b.js.gz").foreach(p.age)
    p.minify.made.clear()
    p.brotli.made.clear()
    p.source("b.js", long("third "))
    p.write(sources)
    assertEquals(p.minify.made.toSeq, Seq("third thi"))
    assertEquals(p.brotli.made.toSeq, Seq("min:third"))
    assertEquals(p.time("a.js"), 1000000000000L, "the file keeps the time a browser asks for")
    assert(p.time("b.js") > 1000000000000L)
    assert(p.time("b.js.br") >= p.time("b.js"))
  }

  place.test("a compressed file is never older than its file") { p =>
    val sources = Seq("a.js" -> p.source("a.js", long("first ")))
    p.write(sources)
    // Another program overwrote the file, a development build for example.
    IO.write(File(p.directory, "a.js"), "something else")
    p.age("a.js.br")
    p.write(sources)
    assertEquals(p.text("a.js"), "min:" + long("first ").take(600))
    assert(p.time("a.js.br") >= p.time("a.js"))
  }

  place.test("a file that left the bundle is deleted, with its compressed forms, and no file of others") { p =>
    val a = "a.js" -> p.source("a.js", long("first "))
    p.write(Seq(a, "old.js" -> p.source("old.js", long("second "))), "old.html" -> p.source("old.html", long("page ")))
    IO.write(File(p.directory, "of-others.txt"), "kept")
    p.write(Seq(a))
    assertEquals(p.paths, Seq("a.js", "a.js.br", "a.js.gz", "of-others.txt"))
  }

  place.test("a file that compressing does not make smaller is served as it is") { p =>
    val file   = File(p.directory.getParentFile, "random.js")
    val random = new Array[Byte](1000)
    scala.util.Random(1).nextBytes(random)
    Files.write(file.toPath, random)
    val larger = new Bundle.Tool:
      val id                                    = "larger"
      def run(files: Seq[(File, File)]): Unit = files.foreach((from, to) => IO.write(to, new Array[Byte](from.length.toInt + 1)))
    val report = Bundle(File(p.directory.getParentFile, "work"), None, larger).write(Seq("random.js" -> file), Nil, p.directory)
    assertEquals(p.paths, Seq("random.js"))
    assertEquals(report.files, Seq(BundleReport.Sizes("random.js", 1000, 1000, 1000)))
  }

  place.test("two files for one path are an error") { p =>
    val error = intercept[sbt.internal.util.MessageOnlyException] {
      p.write(Seq("main.js" -> p.source("a.js", "a")), "main.js" -> p.source("b.js", "b"))
    }
    assert(error.getMessage.contains("main.js: "), error.getMessage)
    assertEquals(p.paths, Nil)
  }
