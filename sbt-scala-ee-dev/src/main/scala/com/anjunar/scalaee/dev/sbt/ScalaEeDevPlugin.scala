package com.anjunar.scalaee.dev.sbt

import java.io.File
import java.nio.file.{Files, StandardCopyOption}
import java.util.concurrent.ConcurrentHashMap

import sbt.*
import sbt.Keys.*
import sbt.nio.Keys.*
import sbt.nio.Watch
import sbt.nio.file.Glob
import xsbti.{CompileFailed, HashedVirtualFileRef, Severity}

/** `sbt dev`: builds the application, starts its server and watches the sources. After a change it builds what the
  * change touches, starts the server again if the server is part of that, and reloads the pages open in the browser. A
  * build that fails is shown over them, and the version before goes on running.
  *
  * The module that holds the server enables the plug-in and names what builds the page:
  *
  * {{{
  * lazy val server = project
  *   .enablePlugins(ScalaEeDevPlugin)
  *   .settings(devPage := { val _ = (client / Compile / fastLinkJS).value })
  * }}}
  *
  * The browser opens `devPort`, 8080 by default. The server listens on another port, which `sbt dev` chooses and tells
  * it in the environment variable `devPortVariable`, `PORT` by default. By default it is the module's main class in a JVM
  * of its own; `devServer` names any other process, such as Node.js.
  */
object ScalaEeDevPlugin extends AutoPlugin:

  override def requires = plugins.JvmPlugin
  override def trigger  = noTrigger

  object autoImport:
    val devPage    = taskKey[Unit]("Builds what the browser loads, for example fastLinkJS of the client; nothing by default.")
    val devServer  = taskKey[DevServer]("How the server is started; by default the main class of this module in a JVM of its own.")
    val devCheck   = taskKey[Unit]("Checks that nobody should wait for: they run once the pages were reloaded, and a failure is shown over them.")
    val devPort    = settingKey[Int]("The port to open in the browser while sbt dev runs; 8080 by default.")
    val devHost    = settingKey[String]("The address sbt dev listens on; 127.0.0.1 by default, which only this computer reaches.")
    val devFiles   = settingKey[Seq[Glob]]("Files to watch beside the sources of the build, such as index.html and style sheets.")
    val devUpdate  = taskKey[Unit]("One round of sbt dev: builds, starts the server again if it changed, and reloads the pages.")
    val devPortVariable =
      settingKey[String]("The environment variable that tells the server its port; PORT by default.")
    val devJavaOptions = settingKey[Seq[String]]("Options of the server's JVM in sbt dev, before those of run: a quick start by default.")

    type DevServer = com.anjunar.scalaee.dev.sbt.DevServer
    val DevServer = com.anjunar.scalaee.dev.sbt.DevServer

  import autoImport.*

  private val devRound = taskKey[Unit]("devUpdate without devCheck.")

  override def globalSettings: Seq[Setting[?]] = Seq(
    commands += dev,
    onUnload := {
      val before = onUnload.value
      state => {
        Sessions.closeAll()
        before(state)
      }
    }
  )

  override def projectSettings: Seq[Setting[?]] = Seq(
    devPage         := Def.uncached(()),
    devCheck        := Def.uncached(()),
    devPort         := 8080,
    devHost         := "127.0.0.1",
    devPortVariable := "PORT",
    devFiles        := Nil,
    // The first compiler alone and the serial collector: a server that lives until the next change starts sooner so.
    devJavaOptions := Seq("-XX:TieredStopAtLevel=1", "-XX:+UseSerialGC", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"),
    devServer      := Def.uncached {
      val main = (Compile / run / mainClass).value.getOrElse(
        throw new MessageOnlyException(s"sbt dev found no main class in ${name.value}: set Compile / run / mainClass, or devServer."))
      val converter = fileConverter.value
      JvmServer(
        java = (Compile / run / javaHome).value.getOrElse(File(sys.props("java.home"))),
        options = devJavaOptions.value ++ (Compile / run / javaOptions).value,
        classpath = (Runtime / fullClasspath).value.map(_.data).map(entry => entry -> converter.toPath(entry).toFile),
        main = main,
        directory = (Compile / run / baseDirectory).value,
        environment = (Compile / run / envVars).value,
        build = (ThisBuild / baseDirectory).value,
        work = target.value / "sbt-dev"
      )
    },
    devRound := Def.uncached {
      val page    = devPage.result.value
      val server  = devServer.result.value
      val log     = streams.value.log
      // The server's output goes on after the task has ended, where the task's own log is closed.
      val print   = (line: String) => state.value.globalLogging.console.println(line)
      val session = Sessions.of(thisProjectRef.value, () => DevSession(devHost.value, devPort.value, devPortVariable.value, print))
      (page, server) match
        case (Result.Value(_), Result.Value(process)) =>
          session.update(process) match
            case Right(restarted) => log.info(s"${if restarted then "Server started" else "Page updated"}: ${session.address}")
            case Left(failure) => throw new MessageOnlyException(failure.title)
        case _ =>
          val causes = Seq(page, server).collect { case Result.Inc(cause) => cause }
          session.failed(BuildFailure.of(causes))
          throw causes.head
    },
    // After the round: what devCheck compiles and starts would otherwise take its processors from it.
    devUpdate := Def.uncached {
      Def.sequential(
        devRound,
        Def.task {
          devCheck.result.value match
            case Result.Value(_)   => ()
            case Result.Inc(cause) =>
              Sessions.running(thisProjectRef.value).foreach(_.failed(BuildFailure.of(Seq(cause))))
              throw cause
        }
      ).value
    },
    devUpdate / aggregate            := false,
    devUpdate / watchTriggers       ++= devFiles.value,
    devUpdate / onChangedBuildSource := ReloadOnSourceChanges,
    devUpdate / watchOnTermination   := {
      val project = thisProjectRef.value
      (action, command, count, state) => {
        Sessions.close(project)
        // What sbt does by default at the end of a watch (Watch.defaultCommandOnTermination, not open to plug-ins), but
        // for the reload that already stands in the commands: a second one would come while the next watch runs, and end it.
        val rest = state.remainingCommands.filterNot(c => c.commandLine.trim.startsWith("~") || c.commandLine.trim == "reload")
        action match
          case Watch.Run(commands)   => state.copy(remainingCommands = commands ++ rest)
          case Watch.Reload          =>
            state.copy(remainingCommands = Exec("reload", state.source) :: Exec(s"~ $count $command", state.source) :: rest.toList)
          // sbt found the change of the build itself, before a round, and ends the watch while it loads the project.
          case Watch.CancelWatch if state.currentCommand.exists(_.commandLine.startsWith("loadp")) =>
            state.log.info("sbt dev goes on with the changed build.")
            state.copy(remainingCommands = Exec(s"~ $count $command", state.source) :: rest.toList)
          case _: Watch.HandleError  => state.copy(remainingCommands = rest).fail
          case _                     => state.copy(remainingCommands = rest)
      }
    }
  )

  /** `dev`: the watch over `devUpdate` of the module that enables the plug-in. */
  private def dev: Command =
    Command.args("dev", "[<project>]") { (state, args) =>
      val extracted = Project.extract(state)
      val projects  = extracted.structure.allProjectRefs.filter(ref => extracted.getOpt(ref / devPort).isDefined)
      projects.filter(ref => args.isEmpty || args.contains(ref.project)) match
        case Seq(ref) => s"~ ${ref.project}/devUpdate" :: state
        case Seq()    =>
          state.log.error(s"sbt dev: no project ${args.mkString(" ")} enables ScalaEeDevPlugin.")
          state.fail
        case several =>
          state.log.error(s"sbt dev: ${several.size} projects enable ScalaEeDevPlugin, name one: ${several.map(_.project).mkString(", ")}.")
          state.fail
    }

/** The sessions that run, by project: a watch keeps its session from one round to the next. */
private[sbt] object Sessions:

  private val open = ConcurrentHashMap[ProjectRef, DevSession]()

  def of(project: ProjectRef, create: () => DevSession): DevSession = open.computeIfAbsent(project, _ => create())

  def running(project: ProjectRef): Option[DevSession] = Option(open.get(project))

  def close(project: ProjectRef): Unit = Option(open.remove(project)).foreach(_.close())

  def closeAll(): Unit = open.keySet.toArray(Array.empty[ProjectRef]).foreach(close)

/** The server as a JVM over a module's run-time class path. */
private[sbt] object JvmServer:

  /** The build's own JARs are copied under the name of their content: the server keeps reading the classes it was started
    * with while the next ones are written, and Windows does not refuse to replace a file that is open. The content is
    * part of the command this way, so that a change of it, and nothing else, starts the server again.
    */
  def apply(
      java: File,
      options: Seq[String],
      classpath: Seq[(HashedVirtualFileRef, File)],
      main: String,
      directory: File,
      environment: Map[String, String],
      build: File,
      work: File
  ): DevServer =
    IO.createDirectory(work)
    val entries = classpath.map { (ref, file) =>
      if file.isDirectory || IO.relativize(build, file).isEmpty then file
      else
        val copy = work / s"${ref.contentHashStr.replaceAll("[^A-Za-z0-9]", "")}-${file.getName}"
        if !copy.exists then
          val part = File.createTempFile("copy", ".jar", work)
          Files.copy(file.toPath, part.toPath, StandardCopyOption.REPLACE_EXISTING)
          Files.move(part.toPath, copy.toPath, StandardCopyOption.REPLACE_EXISTING)
        copy
    }
    // An argument file: the class path of an application is longer than a command line may be on Windows.
    val arguments = Seq("-cp", entries.map(_.getAbsolutePath).mkString(File.pathSeparator), main)
    val text      = arguments.map(a => "\"" + a.replace("\\", "\\\\").replace("\"", "\\\"") + "\"").mkString("\n")
    val file      = work / s"${Hash.toHex(Hash(text)).take(16)}.args"
    IO.write(file, text)
    clean(work, entries.toSet + file)
    val program = File(File(java, "bin"), if scala.util.Properties.isWin then "java.exe" else "java")
    // A class directory, of a module with exportJars := false, keeps its name when its classes change.
    DevServer(program.getAbsolutePath +: options :+ s"@${file.getAbsolutePath}", directory, environment, entries.filter(_.isDirectory))

  /** Takes away the copies of earlier rounds. One that a running server holds open stays until a later round. */
  private def clean(work: File, needed: Set[File]): Unit =
    Option(work.listFiles).toSeq.flatten.filterNot(needed).filter(_.lastModified < System.currentTimeMillis - 60000).foreach(_.delete())

/** What a failed build says: the compiler's messages, or those of the tasks that failed. */
private[sbt] object BuildFailure:

  def of(causes: Seq[Incomplete]): Failure =
    val direct   = causes.flatMap(Incomplete.linearize).flatMap(_.directCause).distinct
    val problems = direct.collect { case e: CompileFailed => e.problems.toSeq }.flatten.filter(_.severity == Severity.Error)
    if problems.nonEmpty then
      val texts = problems.map { problem =>
        val rendered = problem.rendered
        plain(if rendered.isPresent then rendered.get else s"${problem.position}: ${problem.message}")
      }.distinct
      Failure(if texts.size == 1 then "The compiler found an error" else s"The compiler found ${texts.size} errors", texts.mkString("\n\n"))
    else
      val texts = direct.map(e => plain(Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.toString))).distinct
      Failure("The build failed", if texts.isEmpty then "Its messages are in the terminal." else texts.mkString("\n\n"))

  /** Without the colours of a terminal. */
  private def plain(text: String): String = text.replaceAll("\u001b\\[[0-9;]*m", "").stripTrailing
