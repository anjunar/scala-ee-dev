package com.anjunar.scalaee.dev.sbt

/** Why there is no newer version of the application: what the page shows. */
private[sbt] final case class Failure(title: String, text: String)

/** What a page is told: the version of the application that runs, and the failure of the last build if it had one. */
private[sbt] final case class Status(version: String, failure: Option[Failure]):

  def json: String =
    val failed = failure.fold("null")(f => s"""{"title":${Status.quote(f.title)},"text":${Status.quote(f.text)}}""")
    s"""{"version":${Status.quote(version)},"failure":$failed}"""

private[sbt] object Status:

  def quote(text: String): String =
    val out = new StringBuilder(text.length + 16).append('"')
    text.foreach {
      case '"'                      => out.append("\\\"")
      case '\\'                     => out.append("\\\\")
      case '\n'                     => out.append("\\n")
      case c if c < ' ' || c > 126  => out.append(f"\\u${c.toInt}%04x")
      case c                        => out.append(c)
    }
    out.append('"').toString
