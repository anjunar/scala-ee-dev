package com.anjunar.scalaee.dev.sbt

import java.io.{InputStream, OutputStream}
import java.nio.charset.StandardCharsets.ISO_8859_1

/** The first line and the header fields of an HTTP/1.1 message, in the order and the spelling they came in. */
private[sbt] final case class Head(start: String, fields: Vector[(String, String)]):

  def apply(name: String): Option[String] =
    fields.collectFirst { case (key, value) if key.equalsIgnoreCase(name) => value }

  /** Whether a list-valued field such as `Connection` names `token`. */
  def names(name: String, token: String): Boolean =
    fields.exists((key, value) => key.equalsIgnoreCase(name) && value.split(',').exists(_.trim.equalsIgnoreCase(token)))

  def without(names: String*): Head = copy(fields = fields.filterNot((key, _) => names.exists(_.equalsIgnoreCase(key))))

  def set(name: String, value: String): Head = without(name).copy(fields = without(name).fields :+ (name -> value))

  def write(out: OutputStream): Unit =
    val text = fields.map((key, value) => s"$key: $value\r\n").mkString(start + "\r\n", "", "\r\n")
    out.write(text.getBytes(ISO_8859_1))
    out.flush()

private[sbt] object Head:

  private final val Limit = 256 * 1024

  /** Reads up to the empty line and not a byte further; `None` at the end of the stream or for what is no HTTP. */
  def read(in: InputStream): Option[Head] =
    val text  = new java.lang.StringBuilder
    var ended = false
    var c     = 0
    while !ended && c >= 0 && text.length < Limit do
      c = in.read()
      if c >= 0 then text.append(c.toChar)
      val n = text.length
      ended = c == '\n' && n >= 4 && (text.charAt(n - 2) == '\n' || (text.charAt(n - 2) == '\r' && text.charAt(n - 3) == '\n'))
    if ended then Some(parse(text.toString)) else None

  private def parse(text: String): Head =
    val lines = text.linesIterator.toVector
    Head(
      lines.head,
      lines.tail.filter(_.contains(':')).map { line =>
        val (name, value) = line.splitAt(line.indexOf(':'))
        name.trim -> value.drop(1).trim
      }
    )

/** The content of a message body: decoded from chunks, or up to its length, or up to the end of the connection. */
private[sbt] object Body:

  def of(head: Head, in: InputStream): InputStream =
    if head.names("Transfer-Encoding", "chunked") then Chunked(in)
    else head("Content-Length").flatMap(_.toLongOption).fold(in)(Limited(in, _))

  private final class Limited(in: InputStream, length: Long) extends InputStream:
    private var left = length
    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff
    override def read(buffer: Array[Byte], offset: Int, count: Int): Int =
      if left <= 0 then -1
      else
        val n = in.read(buffer, offset, math.min(count.toLong, left).toInt)
        if n > 0 then left -= n
        n

  private final class Chunked(in: InputStream) extends InputStream:
    private var left  = 0L
    private var ended = false

    private def line(): String =
      val text = new StringBuilder
      var c    = in.read()
      while c >= 0 && c != '\n' do
        text.append(c.toChar)
        c = in.read()
      text.toString.trim

    private def next(): Unit =
      val size = line().takeWhile(_ != ';').trim
      left = if size.isEmpty then 0 else java.lang.Long.parseLong(size, 16)
      if left == 0 then
        ended = true
        while line().nonEmpty do ()

    override def read(): Int =
      val one = new Array[Byte](1)
      if read(one, 0, 1) < 0 then -1 else one(0) & 0xff

    override def read(buffer: Array[Byte], offset: Int, count: Int): Int =
      if left == 0 && !ended then next()
      if ended then -1
      else
        val n = in.read(buffer, offset, math.min(count.toLong, left).toInt)
        if n < 0 then ended = true
        else
          left -= n
          if left == 0 then line()
        n
