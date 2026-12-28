# Changelog

## 2.0.0 (2026-12-28)

- Align the development and bundling sbt plugins with the Scala EE 2.0 release.

## 1.2.0 (2026-12-23)

The first version, numbered with the family: `sbt dev` builds an application, starts its server, watches the sources,
starts the server again when it changed and reloads the pages open in the browser. A build that fails is shown over them.

`sbt client/bundle` (`ScalaEeBundlePlugin`) writes what a browser loads in production: the program minified with esbuild,
every text compressed ahead with Brotli and gzip. It prints the sizes and fails above `bundleLimit`.
