// The app's own hands in a page: what lies under a finger, selections, lists and fields that
// Android shows itself. Runs in an isolated world that pages can't see.
(() => {
  "use strict";
  if (globalThis.__bt || typeof __tools !== "function") return;
  const tell = (m) => __tools(JSON.stringify(m));
  const top = window === window.top;
  const lists = new Map();
  let next = 1;

  const deep = (x, y) => {
    let e = document.elementFromPoint(x, y);
    while (e?.shadowRoot) {
      const inner = e.shadowRoot.elementFromPoint(x, y);
      if (!inner || inner === e) break;
      e = inner;
    }
    return e;
  };
  const active = () => {
    let e = document.activeElement;
    while (e?.shadowRoot?.activeElement) e = e.shadowRoot.activeElement;
    return e;
  };
  const TEXT = /^(text|search|url|tel|email|password|number|)$/;
  const isText = (e) => (e?.localName === "input" && TEXT.test(e.type)) || e?.localName === "textarea";
  const editable = (e) => !!e && ((isText(e) && !e.readOnly && !e.disabled) || e.isContentEditable);
  const box = (r) => ({ x: r.x, y: r.y, width: r.width, height: r.height });

  let edits = 0;
  function field(e) {
    const m = { edits, what: "field", type: e.localName === "input" ? e.type : e.localName === "textarea" ? "textarea" : "editable", mode: e.inputMode ?? "", enter: e.enterKeyHint ?? "", rect: box(e.getBoundingClientRect()) };
    if (isText(e)) {
      m.value = m.type === "password" ? "" : e.value;
      try { m.start = e.selectionStart; m.end = e.selectionEnd; } catch {}
      m.start ??= m.value.length;
      m.end ??= m.value.length;
      m.auto = !/^(off|none)$/.test(e.getAttribute("autocapitalize") ?? "") && !/^(email|url|password)$/.test(m.type);
    }
    return m;
  }
  function look() {
    const e = active();
    if (editable(e)) tell(field(e));
    else tell({ what: "blur" });
  }
  let soon = 0;
  const lookSoon = () => { clearTimeout(soon); soon = setTimeout(() => { if (editable(active())) look(); }, 60); };
  addEventListener("focusin", look, true);
  for (const type of ["input", "keyup", "click"]) addEventListener(type, lookSoon, true);
  document.addEventListener("selectionchange", lookSoon, true);
  addEventListener("focusout", () => setTimeout(() => { if (!editable(active())) tell({ what: "blur" }); }), true);

  // Lists and pickers that a browser draws outside the page.
  addEventListener("click", (event) => {
    const e = event.composedPath()[0]?.closest?.("select, input");
    if (!e || e.disabled) return;
    const key = next++;
    if (e.localName === "select" && !e.multiple && e.size < 2) {
      lists.set(key, e);
      const options = [...e.options].map((o, i) => ({ index: i, text: o.label || o.text, group: o.parentElement.localName === "optgroup" ? o.parentElement.label : "", disabled: o.disabled || o.parentElement.disabled === true, selected: o.selected, hidden: o.hidden }));
      tell({ what: "choose", key, kind: "select", options: options.filter((o) => !o.hidden) });
    } else if (e.localName === "select" && e.multiple) {
      lists.set(key, e);
      tell({ what: "choose", key, kind: "multiple", options: [...e.options].map((o, i) => ({ index: i, text: o.label || o.text, group: o.parentElement.localName === "optgroup" ? o.parentElement.label : "", disabled: o.disabled || o.parentElement.disabled === true, selected: o.selected })) });
    } else if (e.localName === "input" && /^(date|time|datetime-local|month|week|color)$/.test(e.type) && !e.readOnly) {
      lists.set(key, e);
      tell({ what: "choose", key, kind: e.type, value: e.value, min: e.min, max: e.max });
    }
  });
  const say = (e, ...types) => { for (const t of types) e.dispatchEvent(new Event(t, { bubbles: true, composed: t === "input" })); };

  if (top) {
    const color = (text) => {
      const d = document.createElement("canvas").getContext("2d");
      if (!d || !text) return 0;
      d.fillStyle = "#000"; d.fillStyle = text;
      const s = d.fillStyle;
      return /^#[0-9a-f]{6}$/.test(s) ? (parseInt(s.slice(1), 16) | 0xff000000) | 0 : 0;
    };
    let last = "";
    const page = () => {
      const icons = [...document.querySelectorAll('link[rel~="icon" i], link[rel="apple-touch-icon" i]')].filter((l) => l.href && !/svg/.test(l.type + l.href));
      const size = (l) => Math.max(0, ...String(l.sizes ?? "").split(" ").map((s) => parseInt(s) || 0));
      icons.sort((a, b) => size(b) - size(a));
      const best = icons.find((l) => size(l) <= 192) ?? icons[0];
      const theme = [...document.querySelectorAll('meta[name="theme-color" i]')].find((m) => !m.media || matchMedia(m.media).matches);
      const m = { what: "page", title: document.title, icon: best?.href ?? (/^https?:$/.test(location.protocol) ? new URL("/favicon.ico", location.href).href : ""), theme: color(theme?.content) };
      const s = JSON.stringify(m);
      if (s !== last) { last = s; tell(m); }
    };
    let watched;
    const watch = () => {
      const title = document.querySelector("title");
      if (title && title !== watched) { watched = title; changes.observe(title, { childList: true, characterData: true, subtree: true }); }
      if (document.readyState !== "loading") page(); else if (title) tell({ what: "title", title: document.title });
    };
    const changes = new MutationObserver(watch);
    const start = () => { if (document.head) changes.observe(document.head, { childList: true }); watch(); };
    if (document.readyState === "loading") addEventListener("DOMContentLoaded", start, { once: true }); else start();
    addEventListener("load", page, { once: true });
  }

  /* Selections */

  const words = typeof Intl.Segmenter === "function" ? new Intl.Segmenter(undefined, { granularity: "word" }) : null;
  const spot = (x, y) => {
    const p = document.caretPositionFromPoint?.(x, y);
    if (p) return { node: p.offsetNode, offset: p.offset };
    const r = document.caretRangeFromPoint?.(x, y);
    return r && { node: r.startContainer, offset: r.startOffset };
  };
  function selection() {
    const e = active(), s = getSelection();
    const pageRange = s.rangeCount && !s.isCollapsed && !(isText(e) && (s.anchorNode === e || e.contains(s.anchorNode)));
    if (isText(e) && !pageRange) {
      const start = e.selectionStart ?? 0, end = e.selectionEnd ?? 0;
      const text = e.type === "password" ? "" : e.value.slice(Math.min(start, end), Math.max(start, end));
      return { text, field: true, rect: box(e.getBoundingClientRect()) };
    }
    if (!s.rangeCount || s.isCollapsed) {
      return editable(e) ? { text: "", field: true, rect: box(e.getBoundingClientRect()) } : {};
    }
    const r = s.getRangeAt(0), rects = [...r.getClientRects()].filter((q) => q.width > 0);
    if (!rects.length) return {};
    const a = rects[0], b = rects[rects.length - 1], n = r.commonAncestorContainer;
    return { text: s.toString(), start: { x: a.left, y: a.bottom }, end: { x: b.right, y: b.bottom }, rect: box(r.getBoundingClientRect()), field: editable(n.nodeType === 1 ? n : n.parentElement) };
  }
  function wordAt(x, y) {
    const p = spot(x, y);
    if (p?.node?.nodeType !== 3) return {};
    const text = p.node.data;
    let from = p.offset, to = p.offset;
    if (words) for (const w of words.segment(text)) {
      if (p.offset >= w.index && p.offset < w.index + w.segment.length + (w.index + w.segment.length === text.length ? 1 : 0)) { from = w.index; to = w.index + w.segment.length; break; }
    } else {
      while (from > 0 && /[\p{L}\p{N}_]/u.test(text[from - 1])) from--;
      while (to < text.length && /[\p{L}\p{N}_]/u.test(text[to])) to++;
    }
    if (!text.slice(from, to).trim()) return {};
    getSelection().setBaseAndExtent(p.node, from, p.node, to);
    return selection();
  }

  globalThis.__bt = {
    at(x, y) {
      const e = deep(x, y);
      if (!e) return {};
      const r = {};
      const a = e.closest?.("a[href], area[href]");
      if (a) { r.link = a.href; r.label = a.textContent.trim().slice(0, 200); }
      const image = e.closest?.("img") ?? (e.localName === "picture" ? e.querySelector("img") : null);
      if (image) { r.image = image.currentSrc || image.src; r.alt = image.alt; }
      if (editable(e)) r.field = true;
      if (e.localName === "iframe") r.inner = true;
      const p = spot(x, y);
      if (p?.node?.nodeType === 3) {
        const q = document.createRange();
        q.selectNodeContents(p.node);
        r.hasText = [...q.getClientRects()].some((c) => x >= c.left - 8 && x <= c.right + 8 && y >= c.top - 6 && y <= c.bottom + 6);
      }
      const s = selection();
      if (s.text) r.text = s.text;
      return r;
    },
    word(x, y) { return wordAt(x, y); },
    fieldAt(x, y) {
      let e = deep(x, y);
      while (e && !editable(e)) e = e.parentElement || e.getRootNode?.().host || null;
      if (!editable(e)) return {};
      if (!isText(e)) while (e.parentElement?.isContentEditable) e = e.parentElement;
      e.focus({ preventScroll: true });
      if (isText(e)) {
        getSelection().removeAllRanges();
        try { e.select(); } catch { try { e.setSelectionRange(0, e.value.length); } catch {} }
      } else {
        const w = wordAt(x, y);
        if (!w.text) getSelection().selectAllChildren(e);
      }
      look();
      return selection();
    },
    drag(end, x, y) {
      const p = spot(x, y), s = getSelection();
      if (!p || !s.rangeCount) return selection();
      const r = s.getRangeAt(0);
      const [n, o] = end ? [r.startContainer, r.startOffset] : [r.endContainer, r.endOffset];
      if (n === p.node && o === p.offset) return selection();
      if (end) s.setBaseAndExtent(n, o, p.node, p.offset); else s.setBaseAndExtent(p.node, p.offset, n, o);
      return selection();
    },
    all() {
      const e = active();
      if (isText(e)) { try { e.select(); } catch { try { e.setSelectionRange(0, e.value.length); } catch {} } }
      else getSelection().selectAllChildren(e?.isContentEditable ? e : document.body);
      return selection();
    },
    selection,
    clear() {
      const e = active(), s = getSelection();
      if (isText(e)) { try { const at = e.selectionEnd ?? 0; e.setSelectionRange(at, at); } catch {} }
      else if (editable(e) && s.rangeCount) s.collapseToEnd();
      else s.removeAllRanges();
      return {};
    },
    find(text, back) {
      if (!text) { getSelection().removeAllRanges(); return { count: 0 }; }
      const found = window.find(text, false, back, true, false, true, false);
      let count = 0;
      const all = (document.body?.innerText ?? "").toLowerCase(), t = text.toLowerCase();
      for (let i = all.indexOf(t); i >= 0 && count < 1000; i = all.indexOf(t, i + t.length)) count++;
      if (found) getSelection().getRangeAt(0)?.startContainer.parentElement?.scrollIntoView({ block: "center" });
      return { found, count };
    },
    // What the keyboard is about to replace. The engine types the text itself, as a person would.
    range(start, end, n) {
      edits = n;
      const e = active();
      if (isText(e)) { try { e.setSelectionRange(start, end); } catch { if (start < end) e.select(); } }
      return {};
    },
    reveal() { const e = active(); if (editable(e)) e.scrollIntoView({ block: "center" }); return {}; },
    chosen(key, value) {
      const e = lists.get(key);
      lists.delete(key);
      if (!e || value === null) return {};
      if (e.localName === "select") {
        const on = new Set(Array.isArray(value) ? value : [value]);
        [...e.options].forEach((o, i) => { o.selected = on.has(i); });
      } else e.value = value;
      say(e, "input", "change");
      return {};
    },
    size: () => ({ width: Math.ceil(document.documentElement.scrollWidth), height: Math.ceil(Math.max(document.body?.getBoundingClientRect().bottom ?? 0, document.body?.scrollHeight ?? 0)) }),
    read(how) {
      if (how === "links") return [...document.links].map((a) => `${a.textContent.trim().replace(/\s+/g, " ")}\n${a.href}`).join("\n\n");
      if (how === "html") return document.documentElement.outerHTML;
      return document.body?.innerText ?? "";
    },
  };
})();
