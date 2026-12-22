# Changelog

## 1.2.0 (not released)

The first version, numbered with the family: `sbt dev` builds an application, starts its server, watches the sources,
starts the server again when it changed and reloads the pages open in the browser. A build that fails is shown over them.

`sbt client/bundle` (`ScalaEeBundlePlugin`) writes what a browser loads in production: the program minified with esbuild,
every text compressed ahead with Brotli and gzip. It prints the sizes and fails above `bundleLimit`.
