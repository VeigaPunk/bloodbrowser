// The GM_ functions a user script asks for with @grant, on top of the extension API that
// api.js put into the same isolated world. The script starts once its stored values are here,
// so that GM_getValue can answer at once.
function (info, script) {
  "use strict";
  const { storage, gm } = chrome;
  const values = new Map(), watchers = new Map(), commands = new Map();
  let next = 1;
  const copy = (v) => (v && typeof v === "object" ? structuredClone(v) : v);

  storage.local.onChanged.addListener((changes) => {
    for (const [key, { oldValue, newValue }] of Object.entries(changes)) {
      const remote = JSON.stringify(values.get(key)) !== JSON.stringify(newValue);
      if (newValue === undefined) values.delete(key); else values.set(key, newValue);
      for (const w of watchers.values()) if (w.key === key) w.f(key, oldValue, newValue, remote);
    }
  });

  const getValue = (key, otherwise) => (values.has(key) ? copy(values.get(key)) : otherwise);
  const setValue = (key, value) => { values.set(key, copy(value)); return storage.local.set({ [key]: value }); };
  const deleteValue = (key) => { values.delete(key); return storage.local.remove(key); };
  const listValues = () => [...values.keys()];
  const addValueChangeListener = (key, f) => { watchers.set(next, { key, f }); return next++; };
  const removeValueChangeListener = (n) => { watchers.delete(n); };

  function xmlhttpRequest(o) {
    const stop = new AbortController();
    const url = new URL(o.url, location.href).href;
    const state = { readyState: 1, status: 0, statusText: "", responseHeaders: "", finalUrl: url, response: null, context: o.context };
    const tell = (name, more) => { Object.assign(state, more); try { o[name]?.call(state, state); } catch (e) { setTimeout(() => { throw e; }); } };
    const timer = o.timeout ? setTimeout(() => stop.abort("timeout"), o.timeout) : 0;
    const done = (async () => {
      try {
        tell("onloadstart");
        const method = (o.method ?? "GET").toUpperCase();
        const r = await gm.fetch(url, { method, headers: o.headers, body: method === "GET" || method === "HEAD" ? undefined : o.data, credentials: o.anonymous ? "omit" : "include", redirect: o.redirect ?? "follow", signal: stop.signal });
        const head = { status: r.status, statusText: r.statusText, finalUrl: r.url, responseHeaders: [...r.headers].map(([k, v]) => `${k}: ${v}`).join("\r\n") };
        tell("onreadystatechange", { ...head, readyState: 2 });
        const total = Number(r.headers.get("content-length")) || 0;
        const parts = [];
        let loaded = 0;
        const reader = r.body?.getReader();
        for (;;) {
          const x = reader ? await reader.read() : { done: true };
          if (x.done) break;
          parts.push(x.value);
          loaded += x.value.length;
          tell("onprogress", { readyState: 3, loaded, total, lengthComputable: total > 0 });
        }
        const blob = new Blob(parts, { type: r.headers.get("content-type") ?? "" });
        const kind = o.responseType ?? "";
        const more = { readyState: 4, loaded, total };
        if (kind === "blob") more.response = blob;
        else if (kind === "arraybuffer") more.response = await blob.arrayBuffer();
        else {
          const text = await blob.text();
          more.responseText = text;
          more.response = text;
          if (kind === "json") { try { more.response = JSON.parse(text); } catch { more.response = null; } }
          if (kind === "document" || /\b(xml|html)\b/.test(blob.type)) {
            const document = new DOMParser().parseFromString(text, /xml/.test(blob.type) && !/html/.test(blob.type) ? "text/xml" : "text/html");
            more.responseXML = document;
            if (kind === "document") more.response = document;
          }
        }
        tell("onreadystatechange", more);
        tell("onload");
        return state;
      } catch (e) {
        const why = stop.signal.aborted ? (stop.signal.reason === "timeout" ? "ontimeout" : "onabort") : "onerror";
        tell(why, { readyState: 4, error: String(e?.message ?? e) });
        throw state;
      } finally {
        clearTimeout(timer);
        tell("onloadend");
      }
    })();
    done.catch(() => {});
    return { abort: () => stop.abort("abort"), done };
  }

  const place = () => document.head ?? document.body ?? document.documentElement;
  function addElement(parent, tag, attributes) {
    if (typeof parent === "string") { attributes = tag; tag = parent; parent = place(); }
    const e = document.createElement(tag);
    for (const [k, v] of Object.entries(attributes ?? {})) if (k === "textContent" || k === "innerHTML") e[k] = v; else e.setAttribute(k, v);
    parent.append(e);
    return e;
  }
  const addStyle = (css) => addElement("style", { textContent: css });
  function openInTab(url, options) {
    const background = typeof options === "object" ? options.active === false : options === true;
    gm.call("gm.openTab", [new URL(url, location.href).href, !background]);
    return { closed: false, close() {}, onclose: null };
  }
  const setClipboard = (text, _, done) => gm.call("gm.clipboard", [String(text)]).then(() => done?.());
  function registerMenuCommand(name, f, options) {
    const key = String((typeof options === "object" && options?.id) || name);
    commands.set(key, f);
    gm.call("gm.menu", [key, String(name)]);
    return key;
  }
  const unregisterMenuCommand = (key) => { commands.delete(String(key)); gm.call("gm.menu", [String(key), null]); };
  gm.onMenu.addListener((key) => commands.get(key)?.(new MouseEvent("click")));
  function notification(a, title, image, onclick) {
    const o = typeof a === "object" ? a : { text: a, title, onclick };
    gm.call("gm.notify", [String(o.title ?? info.name), String(o.text ?? "")]);
    o.ondone?.();
  }
  const getResourceText = (name) => { const r = info.resources[name]; return r && new TextDecoder().decode(Uint8Array.from(atob(r.data), (c) => c.charCodeAt(0))); };
  const getResourceURL = (name) => { const r = info.resources[name]; return r && `data:${r.type.replace(/\s/g, "")};base64,${r.data}`; };
  function download(a, name) {
    const o = typeof a === "object" ? a : { url: a, name };
    return gm.call("gm.download", [new URL(o.url, location.href).href, o.name ?? ""]).then((x) => { o.onload?.(x); return x; }, (e) => { o.onerror?.({ error: e.message }); throw e; });
  }
  const log = (...args) => console.log(`[${info.name}]`, ...args);

  const about = {
    script: { name: info.name, version: info.version, description: info.description, namespace: info.namespace, grant: info.grant },
    scriptMetaStr: info.header, scriptHandler: "Blood Browser", version: "1", injectInto: "content", scriptWillUpdate: false,
  };
  const later = (f) => async (...args) => f(...args);
  const GM = {
    info: about, getValue: later(getValue), setValue: later(setValue), deleteValue: later(deleteValue), listValues: later(listValues),
    addValueChangeListener, removeValueChangeListener, xmlHttpRequest: (o) => { const r = xmlhttpRequest(o); return Object.assign(r.done, { abort: r.abort }); },
    addStyle, addElement, openInTab, setClipboard, registerMenuCommand, unregisterMenuCommand, notification, download, log,
    getResourceText: later(getResourceText), getResourceUrl: later(getResourceURL),
  };
  storage.local.get(null).then((all) => {
    for (const [k, v] of Object.entries(all ?? {})) values.set(k, v);
    script.call(window, GM, about, getValue, setValue, deleteValue, listValues, addValueChangeListener, removeValueChangeListener,
      xmlhttpRequest, addStyle, addElement, openInTab, setClipboard, registerMenuCommand, unregisterMenuCommand,
      notification, getResourceText, getResourceURL, download, log, window);
  });
}
