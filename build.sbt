// Scala EE Dev: root build.
//
// Layout
//   sbt-scala-ee-dev/   the sbt 2 plug-in: `sbt dev` builds, starts the server, watches the sources and reloads the
//                       browser. It depends on sbt and the JDK alone, on no other member of the family, so that it also
//                       serves an application that uses only some of them.
//
// Checks
//   sbtScalaEeDev/testFull   the front (HTTP, WebSocket, the script in the page) and the session, against real sockets
//                            and real processes
//   sbtScalaEeDev/scripted   the published plug-in in builds of its own (src/sbt-test)

import com.jsuereth.sbtpgp.PgpKeys.gpgCommand

ThisBuild / organization         := "com.anjunar"
ThisBuild / organizationName     := "Anjunar"
ThisBuild / organizationHomepage := Some(uri("https://github.com/anjunar"))
// The metadata of the published POMs, as in the siblings: MIT, the owner's choice for every member of the family. No
// e-mail address is published.
ThisBuild / description   := "Scala EE Dev: one sbt command that builds, starts the server and reloads the browser."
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
  .settings(name := "scala-ee-dev-root", publish / skip := true)

lazy val sbtScalaEeDev = project
  .in(file("sbt-scala-ee-dev"))
  .enablePlugins(SbtPlugin)
  .settings(
    name                 := "sbt-scala-ee-dev",
    libraryDependencies  += "org.scalameta" %% "munit" % "1.2.0" % Test,
    Test / fork          := true,
    // Each test build gets a private, empty action cache, so that no earlier run's state is restored instead of built.
    scriptedLaunchOpts ++= Seq(
      "-Xmx1g",
      "-Dplugin.version=" + version.value,
      "-Dsbt.global.localcache=" + (target.value / "scripted-action-cache" / System.currentTimeMillis.toString).getAbsolutePath
    ),
    scriptedBufferLog := false
  )
