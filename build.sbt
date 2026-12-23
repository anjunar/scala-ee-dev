// Scala EE Dev: root build.
//
// Layout
//   sbt-scala-ee-dev/   the sbt 2 plug-ins: `sbt dev` builds, starts the server, watches the sources and reloads the
//                       browser; `sbt client/bundle` writes what a browser loads in production. They depend on sbt and
//                       the JDK alone, on no other member of the family, so that they also serve an application that uses
//                       only some of them.
//
// Checks
//   sbtScalaEeDev/testFull   the front (HTTP, WebSocket, the script in the page) and the session, against real sockets
//                            and real processes; the bundle's files
//   sbtScalaEeDev/scripted   the published plug-ins in builds of their own (src/sbt-test): dev/basic; bundle/basic with
//                            Scala.js, esbuild and Brotli

import com.jsuereth.sbtpgp.PgpKeys.gpgCommand

ThisBuild / organization         := "com.anjunar"
ThisBuild / organizationName     := "Anjunar"
ThisBuild / organizationHomepage := Some(uri("https://github.com/anjunar"))
// The metadata of the published POMs, as in the siblings: MIT, the owner's choice for every member of the family. No
// e-mail address is published.
ThisBuild / description   := "Scala EE Dev: sbt dev builds, starts the server and reloads the browser; sbt bundle minifies and compresses for production."
ThisBuild / homepage      := Some(uri("https://github.com/anjunar/scala-ee-dev"))
ThisBuild / scmInfo       := Some(ScmInfo(uri("https://github.com/anjunar/scala-ee-dev"), "scm:git:https://github.com/anjunar/scala-ee-dev.git"))
ThisBuild / developers    := List(Developer("anjunar", "Patrick Bittner", "", uri("https://github.com/anjunar")))
ThisBuild / licenses      := List(License.MIT)
ThisBuild / pomIncludeRepository := { _ => false }
ThisBuild / publishMavenStyle    := true
ThisBuild / publishTo := {
  if (isSnapshot.value) Some("central-snapshots" at "https://central.sonatype.com/repository/maven-snapshots/")
  else localStaging.value
}
Global / gpgCommand := {
  val windowsDefault = file("C:/Program Files/GnuPG/bin/gpg.exe")
  sys.env.get("GPG_COMMAND")
    .orElse(if (windowsDefault.exists()) Some(windowsDefault.getAbsolutePath) else None)
    .getOrElse("gpg")
}
ThisBuild / versionScheme := Some("early-semver")
ThisBuild / scalaVersion  := "3.9.0"
ThisBuild / scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked")

lazy val root = project
  .in(file("."))
  .aggregate(sbtScalaEeDev)
  .settings(
    name := "scala-ee-dev-root",
    publish / skip := true,
    // Stages signed for Maven Central, where scripts/publish-central.ps1 brings the bundle to: for the owner only.
    addCommandAlias("publishAllSigned", ";sbtScalaEeDev/publishSigned")
  )

lazy val sbtScalaEeDev = project
  .in(file("sbt-scala-ee-dev"))
  .enablePlugins(SbtPlugin)
  .settings(
    name                 := "sbt-scala-ee-dev",
    libraryDependencies  ++= Seq(
      "org.scalameta" %% "munit" % "1.2.0" % Test,
      // For BrotliTool, which `bundle` runs in a JVM of its own. The plug-in downloads it then, with the native library of
      // the platform, and in the same version (ScalaEeBundlePlugin): sbt itself never loads it.
      "com.aayushatharva.brotli4j" % "brotli4j" % "1.24.0" % Provided
    ),
    Test / fork          := true,
    // Each test build gets a private, empty action cache, so that no earlier run's state is restored instead of built.
    scriptedLaunchOpts ++= Seq(
      "-Xmx1g",
      "-Dplugin.version=" + version.value,
      "-Dsbt.global.localcache=" + (target.value / "scripted-action-cache" / System.currentTimeMillis.toString).getAbsolutePath
    ),
    scriptedBufferLog := false
  )
