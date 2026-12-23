# Scala EE Dev

One command for development and one for production.

* `sbt dev` builds an application, starts its server and watches the sources. After a change it builds what the change
  touches, starts the server again if the server is part of that, and reloads the pages open in the browser. When the
  build fails, the compiler's message is shown over the page, and the version before goes on running.
* `sbt client/bundle` writes what a browser loads in production: the program minified, all files compressed ahead with
  Brotli and gzip. It prints the sizes and fails above a limit you set.

Scala EE Dev is a member of the [Scala EE family](https://docs.anjunar.com/en/start/family), Jakarta EE's concepts in
Scala 3. It is an sbt plug-in that depends on sbt and the JDK alone, on no other member: `dev` serves any application whose
server can be told its port, on the JVM or on Node.js, and `bundle` any program in JavaScript.

The family's entry on GitHub, with a link to every library: [anjunar/scala-ee](https://github.com/anjunar/scala-ee)

## Adding it to a build

```scala
// project/plugins.sbt
addSbtPlugin("com.anjunar" % "sbt-scala-ee-dev" % "1.2.0")

// build.sbt: the module that holds the server
lazy val server = project
  .enablePlugins(ScalaEeDevPlugin)
  .settings(
    // What the browser loads, here the client that Scala.js links.
    devPage  := Def.uncached { val _ = (client / Compile / fastLinkJS).value },
    // Files to watch that are not sources of the build.
    devFiles += (ThisBuild / baseDirectory).value.toGlob / "public" / "*.html"
  )
```

It needs sbt 2.1; it is built and checked on JDK 25.

The server has to read its port from the environment:

```scala
val port = sys.env.get("PORT").fold(8080)(_.toInt)
```

Then `sbt dev`, and open http://localhost:8080. Enter or Ctrl+C ends it, with the server. In a build in which several
modules enable the plug-in, `sbt "dev server"` names the one to run.

## Settings of `dev`

| Key | Default | |
|---|---|---|
| `devPage` | nothing | builds what the browser loads |
| `devServer` | the module's main class in a JVM of its own, with the options, variables and directory of `run` | how the server is started |
| `devCheck` | nothing | checks that nobody should wait for: they run once the pages were reloaded, and a failure is shown over them |
| `devFiles` | none | files to watch beside the sources, such as `index.html` and style sheets |
| `devPort` | 8080 | the port to open in the browser |
| `devHost` | `127.0.0.1` | the address `sbt dev` listens on; with the default only this computer reaches it |
| `devPortVariable` | `PORT` | the environment variable that tells the server its port |
| `devJavaOptions` | the first compiler alone, the serial collector, UTF-8 output | options of the server's JVM, before those of `run` |

`devUpdate` is one round without the watch.

### A server on Node.js

`devServer` names any process. `files` are those the program reads when it starts: the server starts again when their
content changes. Files it reads per request, such as the browser's program, do not belong there.

```scala
devServer := Def.uncached {
  val app = (ThisBuild / baseDirectory).value / "target" / "app"
  DevServer(
    command     = Seq("node", "--env-file=start.env", "target/app/server/main.mjs"),
    directory   = (ThisBuild / baseDirectory).value,
    environment = Map("PUBLIC_ORIGIN" -> s"http://localhost:${devPort.value}"),
    files       = Seq(app / "server")
  )
}
```

`devPage` builds the server's module here too, as well as what the browser loads.

## How it works

The browser talks to a small proxy that `sbt dev` runs on `devPort`. The application's server is a process behind it, on
a free port of its own.

* While the server starts again, requests wait in the proxy. No reload meets a closed port.
* The proxy adds one script to each page. Through a WebSocket the script hears that a newer version runs, and reloads
  the page, or that a build failed, and shows why.
* The server starts again only if what it is made of has changed. A change of the client alone leaves the process, and
  what it holds in memory, as it is.
* Every answer gets `Cache-Control: no-store`, because a program that is linked again keeps its address, and the server is
  told that the browser accepts nothing compressed. Neither is therefore to be tested under `sbt dev`.
* A change of `build.sbt` or `project/` loads the build again and goes on.
* On Windows, sbt 2.1.2 can miss a change that goes back to an earlier version and forth again: classes that come from its
  cache all have the same date, and one of the same size counts as unchanged. `sbt run` has the same fault. Any other change
  to the file helps.

## How long a change takes

From saving a file to the change in the browser, with the application of the family's template
([scala-ee.g8](https://github.com/anjunar/scala-ee.g8)) in a cloud container with 4 processors (December 2026, sbt 2.1.2,
JDK 25, five to eight changes each, without the first change after the start, which took about 16 seconds):

| Changed | Seconds |
|---|---|
| text in the client | 2.0 to 3.7 |
| the server | 2.2 to 2.5 |
| the model that client and server share | 3.5 to 4.1 |
| `index.html` | 0.3 to 0.4 |
| an error of the compiler, shown over the page | 0.8 to 1.2 |

A larger application takes longer; most of the time is the compiler's and the linker's.

## The browser's program for production

```scala
// build.sbt: the module of the browser's program
lazy val client = project
  .enablePlugins(ScalaJSPlugin, ScalaEeBundlePlugin)
  .settings(
    scalaJSLinkerConfig ~= (_.withModuleKind(ModuleKind.ESModule)),
    bundleAssets += (ThisBuild / baseDirectory).value / "public",   // index.html, style sheets, pictures
    bundlePath   := "js",                                           // where index.html looks for the program
    bundleLimit  := Some(300_000)                                   // bytes, compressed with Brotli
  )
```

```text
> client/bundle
[info] The browser's program in …/client/bundle:
[info] kB           minified       gzip     Brotli
[info] js/main.js    3,419.7      524.5      382.9
[error] The browser's program has 382915 bytes with Brotli, 82915 more than bundleLimit allows (300000).
```

The program is linked in full (`fullLinkJS`) and minified with [esbuild](https://esbuild.github.io), because Scala.js
writes an ES module with long names and white space. Beside every text the bundle holds its compressed forms, `main.js.br`
and `main.js.gz`, for a server that sends them. Scala EE Servlet does with
`ResourceManager.directory("…").precompressed`, nginx with `gzip_static` and, in its module ngx_brotli, `brotli_static`.

A continuous integration that runs `sbt client/bundle` has the check of the size with it. Set the limit a little above the
size of today: it is there to show the change that makes the pages slower on the day it comes.

| Key | Default | |
|---|---|---|
| `bundle` | | writes the bundle and gives its directory |
| `bundleProgram` | what `fullLinkJS` writes | the directory of the program |
| `bundlePath` | the top | where the program lies in the bundle |
| `bundleAssets` | none | directories whose files go into the bundle as they are; what lies in them at `bundlePath`, such as a development build, stays out |
| `bundleDirectory` | `target/bundle` of the module | where the bundle is written |
| `bundleMinify` | `true` | whether esbuild minifies the program |
| `bundleLimit` | none | the bytes the program may have, all its files together, compressed with Brotli |

Good to know:

* esbuild and Brotli come from Maven Central when `bundle` first needs them, for Linux with glibc, macOS and Windows, on
  x64 and ARM. npm and Node.js are not needed. Both run as processes of their own.
* What did not change is not made again and not written again, so a browser's cache stays valid. Files that left the
  bundle are deleted, files of others in the directory are not.
* The source map stays out of the bundle: it holds the text of every source file.
* A server may take a compressed file that is older than its file for one of an earlier version, as Scala EE Servlet does.
  Whoever copies the bundle keeps the times (`cp -p`, `rsync -t`, `COPY` in a Dockerfile).

The program of [Scala EE Blog](https://github.com/anjunar/scala-ee-blog-projekt), which contains a text editor, went from
12.5 MB as linked to 4.3 MB minified and 0.79 MB with Brotli. At 10 Mbit/s a page of it is usable after 1.3 seconds
instead of 11 (December 2026, Chrome).

## Limits of `dev`

* The page reloads as a whole: what was typed into a form is gone.
* The server starts anew, and what it held in memory is gone. Sessions that should outlive a change belong into a store.
* The sbt server keeps the environment it was started with, and the application inherits it. After a change of a
  variable, `sbt shutdown` comes first.
* The proxy speaks HTTP/1.1 without TLS, and is meant for this computer only.

## Building from source

JDK 25 and sbt 2.1.2.

```powershell
sbt --server -batch sbtScalaEeDev/testFull
sbt --server -batch sbtScalaEeDev/scripted
```

The first runs the proxy and the session against real connections and real processes, the second the published plug-in in
builds of its own, one for `dev` and one for `bundle`. `.github/workflows/ci.yml` runs both on Linux and Windows.

## Documents

[Changelog](CHANGELOG.md), [contributing](CONTRIBUTING.md), [security](SECURITY.md).

## Licence

MIT ([LICENSE](LICENSE)).
