package com.anjunar.scalaee.dev.sbt

import java.io.File

/** How `sbt dev` starts the application's server: a process it stops and starts again when one of these parts changes.
  *
  * @param command
  *   the program and its arguments
  * @param directory
  *   where it runs
  * @param environment
  *   variables added to the environment sbt has; the port to listen on is added to them (`devPortVariable`)
  * @param files
  *   files and directories the program reads when it starts, such as the module a build links for Node.js. The server
  *   starts again if their content changes. A file the server reads per request, such as the browser's program, does not
  *   belong here.
  */
final case class DevServer(
    command: Seq[String],
    directory: File,
    environment: Map[String, String] = Map.empty,
    files: Seq[File] = Nil
)
