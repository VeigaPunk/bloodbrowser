// Runs the content scripts of one extension in one frame, at the time each asks for.
(function (scripts) {
  "use strict";
  const url = location.href.split("#")[0];
  const top = window === window.top;
  const test = (list) => list.some((p) => new RegExp(p).test(url));
  const styles = (css) => {
    try {
      const sheet = new CSSStyleSheet();
      sheet.replaceSync(css);
      document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
    } catch {
      const add = () => { const s = document.createElement("style"); s.textContent = css; (document.head ?? document.documentElement).append(s); };
      if (document.documentElement) add(); else addEventListener("DOMContentLoaded", add, { once: true });
    }
  };
  // "Document start" is when there is a root element, before anything in it runs.
  const rooted = (f) => {
    if (document.documentElement) { f(); return; }
    const o = new MutationObserver(() => { if (document.documentElement) { o.disconnect(); f(); } });
    o.observe(document, { childList: true });
  };
  for (const s of scripts) {
    if ((!top && !s.frames) || !test(s.matches) || test(s.exclude) || (s.include.length && !test(s.include))) continue;
    if (s.css) rooted(() => styles(s.css));
    const run = () => { try { s.js?.call(globalThis); } catch (e) { setTimeout(() => { throw e; }); } };
    if (s.at === "document_start") rooted(run);
    else if (document.readyState === "complete") run();
    else if (s.at === "document_end") document.readyState === "loading" ? addEventListener("DOMContentLoaded", run, { once: true }) : run();
    else if (document.readyState !== "loading") setTimeout(run);
    else addEventListener("DOMContentLoaded", () => setTimeout(run), { once: true });
  }
})
