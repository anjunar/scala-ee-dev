package com.anjunar.scalaee.dev.sbt

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CompletableFuture

import scala.jdk.CollectionConverters.*
import scala.util.Using

/** One `sbt dev`, from its first build to its end: the front the browser talks to, and the application's server behind
  * it. The build calls [[update]] or [[failed]] after each round.
  */
private[sbt] final class DevSession(host: String, port: Int, portVariable: String, print: String => Unit) extends AutoCloseable:

  // Versions of an earlier session are not these: a page still open from it reloads.
  private val start  = System.currentTimeMillis.toHexString
  private var number = 0
  private var status = Status(s"$start-0", None)

  private var running: Option[ServerProcess]                    = None
  private var mark                                              = ""
  @volatile private var target: CompletableFuture[Either[Failure, Int]] = CompletableFuture()

  private val front = DevFront(host, port, () => target.get(), status)

  def address: String = front.address

  /** After a build that passed: starts the server again if what it is made of has changed, then reloads the pages.
    * Answers whether the server was started; a server that ends instead of listening is the [[Failure]].
    */
  def update(server: DevServer): Either[Failure, Boolean] = synchronized {
    val next    = DevSession.markOf(server)
    val restart = next != mark || !running.exists(_.isAlive)
    val outcome = if restart then restarted(server, next) else Right(false)
    outcome match
      case Right(_)      => version(None)
      case Left(failure) => version(Some(failure))
    outcome
  }

  /** After a build that failed: the version before goes on running, with the failure over its pages. */
  def failed(failure: Failure): Unit = synchronized {
    if running.isEmpty then target = settle(Left(failure))
    tell(Some(failure))
  }

  override def close(): Unit = synchronized {
    front.close()
    stop()
    settle(Left(Failure("sbt dev was stopped", "")))
  }

  private def restarted(server: DevServer, next: String): Either[Failure, Boolean] =
    // Requests from here on wait for the next server.
    if target.isDone then target = CompletableFuture()
    stop()
    val process = ServerProcess(server, portVariable, front.address, print)
    running = Some(process)
    mark = next
    val listening =
      try process.awaitListening()
      catch
        case e: InterruptedException => // the round was cancelled
          stop()
          settle(Left(Failure("The start of the server was cancelled", "")))
          throw e
    if listening then
      process.onExit(() => exited(process))
      settle(Right(process.port))
      Right(true)
    else
      val failure =
        if process.isAlive then
          Failure("The server does not listen", s"It was told port ${process.port} in the variable $portVariable.\n${process.said}")
        else process.ended("The server ended while it started")
      stop()
      settle(Left(failure))
      Left(failure)

  /** The server ended by itself. The next change starts it again, whatever that change is. */
  private def exited(process: ServerProcess): Unit = synchronized {
    if running.contains(process) then
      val failure = process.ended("The server has ended")
      running = None
      target = CompletableFuture()
      settle(Left(failure))
      tell(Some(failure))
      print(failure.title)
  }

  private def stop(): Unit =
    val before = running
    running = None
    before.foreach(_.stop())

  private def settle(value: Either[Failure, Int]): CompletableFuture[Either[Failure, Int]] =
    target.complete(value)
    target

  private def version(failure: Option[Failure]): Unit =
    number += 1
    status = Status(s"$start-$number", failure)
    front.publish(status)

  private def tell(failure: Option[Failure]): Unit =
    status = status.copy(failure = failure)
    front.publish(status)

private[sbt] object DevSession:

  /** What decides whether the server starts again: how it is started, and the content of its files. */
  def markOf(server: DevServer): String =
    val digest = MessageDigest.getInstance("SHA-256")
    def add(text: String): Unit = digest.update(text.getBytes("UTF-8") :+ 0.toByte)
    server.command.foreach(add)
    add(server.directory.getPath)
    server.environment.toSeq.sorted.foreach((name, value) => add(s"$name=$value"))
    for
      top  <- server.files
      file <- contentOf(top)
    do
      add(file.getPath)
      digest.update(Files.readAllBytes(file.toPath))
    java.util.HexFormat.of.formatHex(digest.digest())

  private def contentOf(top: File): Seq[File] =
    if top.isDirectory then
      Using.resource(Files.walk(top.toPath))(_.iterator.asScala.map(_.toFile).filter(_.isFile).toVector.sortBy(_.getPath))
    else if top.isFile then Seq(top)
    else Nil
