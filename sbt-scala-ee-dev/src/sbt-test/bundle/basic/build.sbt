// The program of a client in Scala.js, minified by the esbuild and compressed by the Brotli of this platform.
import java.nio.file.Files
import java.util.zip.GZIPInputStream

import org.scalajs.linker.interface.ModuleKind

ThisBuild / scalaVersion := "3.9.0"

lazy val client = project
  .enablePlugins(ScalaJSPlugin, ScalaEeBundlePlugin)
  .settings(
    scalaJSUseMainModuleInitializer := true,
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)),
    bundlePath      := "js",
    bundleAssets    += (ThisBuild / baseDirectory).value / "public",
    bundleDirectory := (ThisBuild / baseDirectory).value / "dist"
  )

/** A program that no Scala.js made. */
lazy val plain = project
  .enablePlugins(ScalaEeBundlePlugin)
  .settings(
    bundleProgram   := Def.uncached((ThisBuild / baseDirectory).value / "scripts"),
    bundleMinify    := false,
    bundleDirectory := (ThisBuild / baseDirectory).value / "plain-dist"
  )

lazy val none = project.enablePlugins(ScalaEeBundlePlugin)

def dist(path: String): File = file("dist") / path

lazy val root = project
  .in(file("."))
  .settings(
    TaskKey[Unit]("checkProgram") := Def.uncached {
      val linked  = IO.read((client / Compile / fullLinkJSOutput).value / "main.js")
      val program = IO.read(dist("js/main.js"))
      if !program.contains("Hallo Jörg, héllo wörld") then sys.error("the text of the program, and as it is written")
      if program.length > linked.length * 2 / 3 then sys.error(s"${program.length} of ${linked.length} characters are left")
      if program.contains("sourceMappingURL") || dist("js/main.js.map").exists then sys.error("a source map")
      val brotli = Files.size(dist("js/main.js.br").toPath)
      val gzip   = GZIPInputStream(Files.newInputStream(dist("js/main.js.gz").toPath))
      if String(gzip.readAllBytes, "UTF-8") != program then sys.error("gzip")
      if brotli >= Files.size(dist("js/main.js.gz").toPath) then sys.error(s"Brotli: $brotli bytes")
      if dist("js/development.js").exists then sys.error("a development build from public/js")
    }
  )
