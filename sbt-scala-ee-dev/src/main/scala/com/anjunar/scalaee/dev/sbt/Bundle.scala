package com.anjunar.scalaee.dev.sbt

import java.io.{ByteArrayOutputStream, File}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path, StandardCopyOption}
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.{Deflater, GZIPOutputStream}

import scala.collection.mutable
import scala.sys.process.{Process, ProcessLogger}

import sbt.*

/** What `sbt bundle` measured: the files of the browser's program, by their paths in the bundle, in bytes. */
private[sbt] final case class BundleReport(files: Seq[BundleReport.Sizes]):
  def total: BundleReport.Sizes = BundleReport.Sizes("together", files.map(_.size).sum, files.map(_.gzip).sum, files.map(_.brotli).sum)

  /** A line for each file, with the sizes a browser loads. */
  def lines: Seq[String] =
    val rows  = if files.size == 1 then files else files :+ total
    val width = (rows.map(_.path.length) :+ 0).max
    String.format(Locale.ROOT, s"%-${width}s %10s %10s %10s", "kB", "minified", "gzip", "Brotli") +:
      rows.map(r => String.format(Locale.ROOT, s"%-${width}s %10s %10s %10s", r.path, kB(r.size), kB(r.gzip), kB(r.brotli)))

  private def kB(bytes: Long): String = String.format(Locale.ROOT, "%,.1f", Double.box(bytes / 1000.0))

private[sbt] object BundleReport:
  /** `gzip` and `brotli` are the file's own size where compressing it saves nothing. */
  final case class Sizes(path: String, size: Long, gzip: Long, brotli: Long)

/** Writes the files a server gives to browsers: the program, minified, and what lies beside it, each with its compressed
  * forms `.br` and `.gz`.
  *
  * What was minified and compressed is kept under the hash of its content, so that a file that did not change costs
  * nothing. A file in the directory that already has its content is left as it is, and with it the time that a browser's
  * cache asks for.
  *
  * @param work   for the kept results and the list of the files written
  * @param minify minifies the first file of each pair into the second; `None` leaves the program as it was linked
  * @param brotli compresses the first file of each pair into the second
  */
private[sbt] final class Bundle(work: File, minify: Option[Bundle.Tool], brotli: Bundle.Tool):
  import Bundle.*

  /** `program` and `assets` by their paths in `directory`, with `/` between names. */
  def write(program: Seq[(String, File)], assets: Seq[(String, File)], directory: File): BundleReport =
    val twice = (program ++ assets).groupBy(_._1).collect { case (path, files) if files.size > 1 => s"$path: ${files.map(_._2).mkString(", ")}" }
    if twice.nonEmpty then throw new MessageOnlyException(s"Two files for one path of the bundle:\n${twice.toSeq.sorted.mkString("\n")}")

    val kept             = Kept(File(work, "kept"))
    val (scripts, other) = program.partition((path, _) => minify.isDefined && isScript(path))
    val minified         = minify.fold(Map.empty[File, File])(tool => kept("minified", tool, scripts.map(_._2)))
    val files            = scripts.map((path, file) => path -> minified(file)) ++ other ++ assets
    val textual          = files.filter((path, file) => isText(path) && file.length >= SmallestText).map(_._2)
    val gz               = kept("gz", Gzip, textual)
    val br               = kept("br", brotli, textual)

    val written = mutable.LinkedHashSet.empty[String]
    def smaller(file: File, compressed: Map[File, File]): Option[File] = compressed.get(file).filter(_.length < file.length)
    files.foreach { (path, file) =>
      val changed = put(file, File(directory, path), always = false)
      written += path
      // After their file, and again whenever it was: a server leaves a compressed file alone that is older than its file.
      Seq(".gz" -> gz, ".br" -> br).foreach { (suffix, results) =>
        smaller(file, results).foreach { compressed =>
          put(compressed, File(directory, path + suffix), always = changed)
          written += path + suffix
        }
      }
    }
    forget(directory, written.toSet)
    kept.clean()
    val paths = program.map(_._1).toSet
    BundleReport(files.collect { case (path, file) if paths(path) =>
      BundleReport.Sizes(path, file.length, smaller(file, gz).getOrElse(file).length, smaller(file, br).getOrElse(file).length)
    }.sortBy(-_.size))

  /** Deletes what the round before wrote and this one did not. Nothing else: the directory may hold files of others. */
  private def forget(directory: File, written: Set[String]): Unit =
    val list   = File(work, "files.txt")
    val before = if list.exists then IO.readLines(list) else Nil
    before match
      case place :: paths if place == directory.getAbsolutePath => paths.filterNot(written).foreach(path => Files.deleteIfExists(File(directory, path).toPath))
      case _                                                    => ()
    IO.writeLines(list, directory.getAbsolutePath +: written.toSeq.sorted)

private[sbt] object Bundle:

  /** Turns the first file of each pair into the second. `id` names it with its version and options: what one made is not
    * taken for the work of another.
    */
  trait Tool:
    def id: String
    def run(files: Seq[(File, File)]): Unit

  /** Smaller texts gain nothing that is worth a second file. */
  private val SmallestText = 256L

  private val TextExtensions =
    Set("css", "csv", "htm", "html", "ico", "js", "json", "map", "md", "mjs", "svg", "ttf", "txt", "wasm", "webmanifest", "xml")

  private def extension(path: String): String = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT)
  private def isText(path: String): Boolean   = TextExtensions(extension(path))
  private def isScript(path: String): Boolean = Set("js", "mjs")(extension(path))

  /** The files below `directory`, by their paths in it. */
  def below(directory: File): Seq[(String, File)] =
    if directory.isDirectory then
      (directory ** AllPassFilter).get().filter(_.isFile).flatMap(file => IO.relativize(directory, file).map(_.replace('\\', '/') -> file)).sortBy(_._1)
    else Nil

  /** Writes `source` at `target` unless its content is there already; true if it wrote. A reader sees the old file or the
    * new one, never a part.
    */
  private def put(source: File, target: File, always: Boolean): Boolean =
    val same = !always && target.isFile && Files.mismatch(source.toPath, target.toPath) == -1
    if !same then
      IO.createDirectory(target.getParentFile)
      val part = Files.createTempFile(target.getParentFile.toPath, ".bundle", ".part")
      try
        Files.write(part, Files.readAllBytes(source.toPath))
        // Of the user alone is what a temporary file is; a server may run as another.
        part.toFile.setReadable(true, false)
        Files.move(part, target.toPath, StandardCopyOption.REPLACE_EXISTING)
      finally Files.deleteIfExists(part)
    !same

  /** Results by the hash of what they were made from. */
  private final class Kept(directory: File):
    private val used = mutable.Set.empty[String]

    def apply(kind: String, tool: Tool, files: Seq[File]): Map[File, File] =
      IO.createDirectory(directory)
      val results = files.distinct.map(file => file -> File(directory, s"${hash(file, tool.id)}.$kind"))
      used ++= results.map(_._2.getName)
      val missing = results.filterNot(_._2.isFile).distinctBy(_._2)
      if missing.nonEmpty then
        val parts = missing.map((file, result) => (file, File(directory, result.getName + ".part"), result))
        tool.run(parts.map((file, part, _) => file -> part))
        parts.foreach((_, part, result) => Files.move(part.toPath, result.toPath, StandardCopyOption.REPLACE_EXISTING))
      results.toMap

    /** Deletes the results this round had no use for. */
    def clean(): Unit = Option(directory.listFiles).toSeq.flatten.filterNot(f => used(f.getName)).foreach(_.delete())

    private def hash(file: File, id: String): String =
      val digest = MessageDigest.getInstance("SHA-256")
      digest.update(id.getBytes(UTF_8))
      digest.update(0.toByte)
      digest.digest(Files.readAllBytes(file.toPath)).map(b => f"${b & 0xff}%02x").mkString

  /** gzip at its highest level, from the JDK. */
  object Gzip extends Tool:
    val id = "gzip 9"
    def run(files: Seq[(File, File)]): Unit = files.foreach { (from, to) =>
      val bytes = ByteArrayOutputStream()
      val gzip  = new GZIPOutputStream(bytes) { `def`.setLevel(Deflater.BEST_COMPRESSION) }
      gzip.write(Files.readAllBytes(from.toPath))
      gzip.close()
      Files.write(to.toPath, bytes.toByteArray)
    }

  /** esbuild, a program of its own. It shortens the names of variables and leaves out white space and comments; modules,
    * their exports and the names of members stay as they are.
    */
  final class Esbuild(version: String, program: => File, work: File) extends Tool:
    private val options = Seq("--minify", "--charset=utf8", "--legal-comments=none", "--log-level=warning")
    val id              = s"esbuild $version ${options.mkString(" ")}"

    def run(files: Seq[(File, File)]): Unit =
      val executable = program
      // As many at a time as fit into a command line of Windows.
      files.grouped(64).foreach { group =>
        IO.withTemporaryDirectory { out =>
          val named = group.zipWithIndex.map { case ((from, to), i) => (s"$i", from, to) }
          val entries = named.map((name, from, _) => s"$name=${from.getAbsolutePath}")
          call("esbuild", executable.getAbsolutePath +: entries :++ options :+ s"--outdir=${out.getAbsolutePath}", work)
          named.foreach((name, _, to) => Files.move(File(out, s"$name.js").toPath, to.toPath, StandardCopyOption.REPLACE_EXISTING))
        }
      }

  /** [[BrotliTool]] in a JVM of its own. */
  final class Brotli(version: String, java: File, classpath: => Seq[File], work: File) extends Tool:
    val id = s"brotli4j $version quality 11 window 24"

    def run(files: Seq[(File, File)]): Unit =
      val own  = File(classOf[BrotliTool].getProtectionDomain.getCodeSource.getLocation.toURI)
      val jars = classpath
      IO.withTemporaryDirectory { directory =>
        val list = File(directory, "files.txt")
        IO.writeLines(list, files.flatMap((from, to) => Seq(from.getAbsolutePath, to.getAbsolutePath)))
        val program = File(File(java, "bin"), if scala.util.Properties.isWin then "java.exe" else "java")
        call(
          "Brotli",
          Seq(program.getAbsolutePath, "--enable-native-access=ALL-UNNAMED", "-cp", (own +: jars).map(_.getAbsolutePath).mkString(File.pathSeparator),
            classOf[BrotliTool].getName, list.getAbsolutePath),
          work
        )
      }

  /** Runs a program to its end. What it says is only of interest if it fails. */
  private def call(name: String, command: Seq[String], directory: File): Unit =
    val said = StringBuffer()
    IO.createDirectory(directory)
    val code = Process(command, directory).!(ProcessLogger(line => { val _ = said.append(line).append('\n') }))
    if code != 0 then throw new MessageOnlyException(s"$name ended with $code:\n$said")
