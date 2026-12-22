# Security policy

## Reporting a vulnerability

Please do not open a public issue, discussion or pull request for a vulnerability. Report it privately with
[this form](https://github.com/anjunar/scala-ee-dev/security/advisories/new), which is also behind "Report a
vulnerability" on the repository's Security tab. If GitHub does not offer you the form, open an issue that says only
that you have a security report, without any detail, and you will be given a private channel.

A report is most useful when it has

- the version or the commit, the operating system and the browser;
- what an attacker can do, and what they need for it;
- the smallest program or input that shows it.

The fix is prepared in private. When a release has it, the advisory is published, with your name if you want that. The
project has one maintainer, so an answer can take some days.

## What counts

`sbt dev` listens on `127.0.0.1` and is a tool for the computer of a developer. What it guards against is another site
open in the same browser: that site must not read the sources a compiler message quotes. A setting of `devHost` that
opens the address to a network opens it to everybody in that network.
