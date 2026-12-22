// Scala EE Dev: what `sbt dev` adds to a page. It listens for the build, reloads the page when a newer version of the
// application runs and shows a failure over the page. It takes its own element out, so that a page the server rendered
// is hydrated as the server wrote it, and sets styles only through the CSSOM, which a Content-Security-Policy allows.
(function () {
  "use strict";
  var element = document.currentScript;
  var version = new URL(element.src).searchParams.get("v");
  element.remove();

  var overlay = null;

  function part(parent, name, css, text) {
    var node = document.createElement(name);
    node.style.cssText = css;
    if (text) node.textContent = text;
    parent.appendChild(node);
    return node;
  }

  function hide() {
    if (overlay) overlay.remove();
    overlay = null;
  }

  function show(failure) {
    hide();
    overlay = document.createElement("scala-ee-dev");
    overlay.style.cssText = "position:fixed;inset:0;z-index:2147483647;display:block";
    var root = overlay.attachShadow({ mode: "open" });
    var back = part(root, "div", "position:absolute;inset:0;overflow:auto;background:rgba(15,18,26,.72);padding:5vh 4vw");
    var box = part(back, "div", "max-width:1100px;margin:0 auto;background:#fcfcfd;color:#141923;border-radius:10px;" +
      "border-top:6px solid #b31c2e;padding:24px 28px;font:16px/1.5 system-ui,sans-serif;box-shadow:0 20px 60px rgba(0,0,0,.4)");
    box.setAttribute("role", "alert");
    var close = part(box, "button", "float:right;font:inherit;border:1px solid #dce1ea;border-radius:6px;background:#fff;" +
      "color:#434e60;padding:4px 12px;cursor:pointer", "Close");
    close.addEventListener("click", hide);
    part(box, "div", "font-size:20px;font-weight:650;margin-bottom:14px", failure.title);
    part(box, "pre", "margin:0;overflow:auto;font:13px/1.55 ui-monospace,Consolas,Menlo,monospace;white-space:pre", failure.text);
    part(box, "div", "margin-top:16px;color:#667387;font-size:14px", "The page reloads as soon as the build passes again.");
    document.documentElement.appendChild(overlay);
  }

  function listen(pause) {
    var socket = new WebSocket((location.protocol === "https:" ? "wss://" : "ws://") + location.host + "/__scala-ee-dev/events");
    socket.addEventListener("message", function (event) {
      pause = 250;
      var status = JSON.parse(event.data);
      if (status.failure) show(status.failure);
      else if (status.version !== version) location.reload();
      else hide();
    });
    // `sbt dev` was stopped, or started again: try again, less often with time.
    socket.addEventListener("close", function () {
      setTimeout(function () { listen(Math.min(pause * 1.5, 3000)); }, pause);
    });
  }

  listen(250);
})();
