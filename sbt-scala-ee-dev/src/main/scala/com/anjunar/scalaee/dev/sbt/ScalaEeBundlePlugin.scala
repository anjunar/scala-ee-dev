package com.anjunar.scalaee.dev.sbt

import java.io.File

import sbt.*
import sbt.Keys.*

/** `bundle`: what a server gives to browsers in production, in one directory. The browser's program is linked in full
  * and minified, the files beside it are copied, and each gets its compressed forms, `.br` (Brotli) and `.gz` (gzip), for
  * a server that sends them, such as Scala EE Servlet's with `ResourceManager.directory("…").precompressed`.
  *
  * The module of the browser's program enables the plug-in:
  *
  * {{{
  * lazy val client = project
  *   .enablePlugins(ScalaJSPlugin, ScalaEeBundlePlugin)
  *   .settings(
  *     bundlePath   := "js",
  *     bundleAssets += (ThisBuild / baseDirectory).value / "public",
  *     bundleLimit  := Some(300_000)
  *   )
  * }}}
  *
  * `sbt client/bundle` prints the sizes and fails if the program is larger than `bundleLimit`, which makes it the check
  * for a continuous integration as well.
  */
object ScalaEeBundlePlugin extends AutoPlugin:

  override def requires = plugins.JvmPlugin
  override def trigger  = noTrigger

  object autoImport:
    val bundle          = taskKey[File]("Writes what a server gives to browsers in production: the program minified, the files beside it, all compressed ahead.")
    val bundleProgram   = taskKey[File]("The directory of the program to minify; by default what Scala.js links in full (fullLinkJS).")
    val bundlePath      = settingKey[String]("Where the program lies in the bundle, such as js; at its top by default.")
    val bundleAssets    = settingKey[Seq[File]]("Directories whose files go into the bundle as they are, such as index.html and style sheets.")
    val bundleDirectory = settingKey[File]("The directory the bundle is written to; target/bundle of the module by default.")
    val bundleMinify    = settingKey[Boolean]("Whether esbuild minifies the program; true by default.")
    val bundleLimit     = settingKey[Option[Int]]("How many bytes the program may have, compressed with Brotli; bundle fails above it. No limit by default.")

  import autoImport.*

  /** The tools come from Maven Central, for the platform the build runs on, when `bundle` first needs them. */
  private val EsbuildVersion = "0.28.2"
  // The same as in build.sbt, which compiles BrotliTool with it.
  private val BrotliVersion = "1.24.0"

  override def projectSettings: Seq[Setting[?]] = Seq(
    bundlePath      := "",
    bundleAssets    := Nil,
    bundleDirectory := target.value / "bundle",
    bundleMinify    := true,
    bundleLimit     := None,
    // Scala.js' own key, by its name: this plug-in serves a build without Scala.js as well.
    bundleProgram   := Def.uncached {
      (Compile / TaskKey[File]("fullLinkJSOutput")).?.value.getOrElse(
        throw new MessageOnlyException(s"bundle found no Scala.js program in ${name.value}: enable ScalaJSPlugin, or set bundleProgram."))
    },
    bundle := Def.uncached {
      val log      = streams.value.log
      val work     = target.value / "sbt-bundle"
      val resolver = dependencyResolution.value
      def download(module: ModuleID): Seq[File] =
        resolver.retrieve(module, None, work / "tools", log).fold(w => throw w.resolveException, identity)

      val esbuild = Option.when(bundleMinify.value)(Bundle.Esbuild(EsbuildVersion, esbuildProgram(download, work / "tools"), work))
      val brotli  = Bundle.Brotli(
        BrotliVersion,
        java = File(sys.props("java.home")),
        classpath = Seq("brotli4j", s"native-${BundleTools.brotli}").flatMap(name => download("com.aayushatharva.brotli4j" % name % BrotliVersion)).distinct,
        work = work
      )
      val place   = bundlePath.value.split('/').filter(_.nonEmpty).map(_ + "/").mkString
      // The source map names every source file and holds its text; whoever wants it to be public adds it to bundleAssets.
      val program = Bundle.below(bundleProgram.value).filterNot((path, _) => path.endsWith(".map"))
      if program.isEmpty then throw new MessageOnlyException(s"bundle found no program in ${bundleProgram.value}.")
      val assets  = bundleAssets.value.flatMap(Bundle.below).filterNot((path, _) => place.nonEmpty && path.startsWith(place))
      val report  = Bundle(work, esbuild, brotli).write(program.map((path, file) => place + path -> file), assets, bundleDirectory.value)

      log.info(s"The browser's program in ${bundleDirectory.value}:")
      report.lines.foreach(line => log.info(line))
      bundleLimit.value.foreach { limit =>
        val size = report.total.brotli
        if size > limit then
          throw new MessageOnlyException(s"The browser's program has $size bytes with Brotli, ${size - limit} more than bundleLimit allows ($limit).")
      }
      bundleDirectory.value
    }
  )

  /** esbuild's program out of the JAR that brings npm's package of this platform to Maven Central. */
  private def esbuildProgram(download: ModuleID => Seq[File], tools: File): File =
    val platform = BundleTools.esbuild
    val name     = if platform.startsWith("win32") then "esbuild.exe" else "esbuild"
    val program  = tools / s"esbuild-$EsbuildVersion-$platform" / name
    if !program.isFile then
      val jars  = download("org.mvnpm.at.esbuild" % platform % EsbuildVersion)
      IO.withTemporaryDirectory { directory =>
        val found = jars.flatMap(jar => IO.unzip(jar, directory, (entry: String) => entry.endsWith(s"/$name"))).headOption
          .getOrElse(throw new MessageOnlyException(s"No $name in ${jars.mkString(", ")}"))
        IO.move(found, program)
      }
      program.setExecutable(true)
    program

/** The names under which the tools' builds for this platform are published. */
private[sbt] object BundleTools:
  private val system = sys.props("os.name").toLowerCase(java.util.Locale.ROOT)
  private val arm    = sys.props("os.arch") == "aarch64"

  private def of(windows: String, mac: String, linux: String): String =
    if system.contains("windows") then windows else if system.contains("mac") then mac else linux

  def esbuild: String = of("win32", "darwin", "linux") + (if arm then "-arm64" else "-x64")
  def brotli: String  = of("windows", "osx", "linux") + (if arm then "-aarch64" else "-x86_64")
