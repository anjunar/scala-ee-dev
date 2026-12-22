package com.anjunar.scalaee.dev.sbt

import java.io.{BufferedReader, IOException, InputStreamReader}
import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit

import scala.collection.mutable
import scala.jdk.CollectionConverters.*
import scala.util.Using

/** The application's server as a process, on a free port that the variable `portVariable` tells it. Its output goes to
  * `print` line by line, where the address the server names is replaced by `address`, which is the one to open; the last
  * lines are kept for the page, should the process end.
  */
private[sbt] final class ServerProcess(server: DevServer, portVariable: String, address: String, print: String => Unit):

  /** Where the server listens. A port of its own for every start: the one before may not be free yet. */
  val port: Int = Using.resource(new ServerSocket(0, 1, InetAddress.getLoopbackAddress))(_.getLocalPort)

  private val tail = mutable.Queue.empty[String]

  private val process: Process =
    val builder = new ProcessBuilder(server.command*).directory(server.directory).redirectErrorStream(true)
    builder.environment.putAll(server.environment.asJava)
    builder.environment.put(portVariable, port.toString)
    builder.start()

  private val output = Thread.ofVirtual().start { () =>
    try
      Using.resource(BufferedReader(InputStreamReader(process.getInputStream, UTF_8))) { lines =>
        Iterator.continually(lines.readLine()).takeWhile(_ != null).foreach { line =>
          tail.synchronized {
            tail.enqueue(line)
            if tail.size > 60 then tail.dequeue()
          }
          print(line.replace(s"http://localhost:$port", address).replace(s"http://127.0.0.1:$port", address))
        }
      }
    catch case _: IOException => ()
  }

  // sbt may end without a word to anyone; the server goes with it.
  private val hook = Thread(() => kill())
  Runtime.getRuntime.addShutdownHook(hook)

  def isAlive: Boolean = process.isAlive

  /** Calls `action` when the process has ended, after its last line was read. */
  def onExit(action: () => Unit): Unit =
    process.onExit().thenRun { () =>
      output.join(java.time.Duration.ofSeconds(1))
      action()
    }

  /** Waits until the server accepts a connection; `false` if it ended before, or did not in two minutes. */
  def awaitListening(): Boolean =
    val started   = System.nanoTime()
    var hinted    = false
    var listening = false
    def seconds   = (System.nanoTime() - started) / 1000000000
    while !listening && process.isAlive && seconds < 120 do
      listening = Using.resource(new Socket) { probe =>
        try { probe.connect(InetSocketAddress(InetAddress.getLoopbackAddress, port), 1000); true }
        catch case _: IOException => false
      }
      if !listening then
        if seconds >= 10 && !hinted then
          hinted = true
          print(s"The server does not listen on port $port yet. Does it read the variable $portVariable? devPortVariable sets another.")
        Thread.sleep(15)
    listening

  /** Why the server is not there any more: its exit code and what it said last. */
  def ended(title: String): Failure =
    output.join(java.time.Duration.ofSeconds(1))
    Failure(s"$title (exit code ${process.exitValue})", said)

  /** The last lines of the output. */
  def said: String = tail.synchronized(tail.mkString("\n"))

  /** Asks the server to end, and ends it after five seconds. */
  def stop(): Unit =
    val children = process.descendants.toList.asScala
    children.foreach(_.destroy())
    process.destroy()
    if !process.waitFor(5, TimeUnit.SECONDS) then process.destroyForcibly().waitFor()
    children.filter(_.isAlive).foreach(_.destroyForcibly())
    try Runtime.getRuntime.removeShutdownHook(hook)
    catch case _: IllegalStateException => () // the JVM ends already

  private def kill(): Unit =
    process.descendants.forEach(child => child.destroyForcibly())
    process.destroyForcibly()
