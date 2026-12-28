// What the Android app's gm.js stands on here: the few calls it makes, answered by the app.
() => {
  "use strict";
  const call = (name, ...args) => webkit.messageHandlers.blood.postMessage({ name, args: args.map((a) => (a === undefined ? null : a)) });
  const event = () => {
    const all = new Set();
    return {
      addListener: (f) => { all.add(f); }, removeListener: (f) => { all.delete(f); },
      tell: (...args) => { for (const f of all) { try { f(...args); } catch (e) { setTimeout(() => { throw e; }); } } },
    };
  };
  const changed = event(), menu = event();
  globalThis.__blood = { changed: (c) => changed.tell(c), menu: (key) => menu.tell(key) };

  const base64 = (bytes) => { let s = ""; for (let i = 0; i < bytes.length; i += 32768) s += String.fromCharCode(...bytes.subarray(i, i + 32768)); return btoa(s); };
  async function fetch(url, o) {
    const headers = {};
    for (const [k, v] of Object.entries(o.headers ?? {})) headers[k] = String(v);
    let body = null;
    if (o.body !== undefined && o.body !== null) {
      const r = new Response(o.body);
      body = base64(new Uint8Array(await r.arrayBuffer()));
      const type = r.headers.get("content-type");
      if (type && !Object.keys(headers).some((k) => k.toLowerCase() === "content-type")) headers["Content-Type"] = type;
    }
    const stopped = new Promise((_, no) => o.signal?.addEventListener("abort", () => no(new Error("aborted")), { once: true }));
    const r = await Promise.race([call("gm.fetch", { url, method: o.method, headers, body, cookies: o.credentials !== "omit" }), stopped]);
    const bytes = Uint8Array.from(atob(r.body), (c) => c.charCodeAt(0));
    let read = false;
    return {
      status: r.status, statusText: r.statusText, url: r.url, headers: new Headers(r.headers),
      body: { getReader: () => ({ read: async () => (read || !bytes.length ? { done: true } : ((read = true), { done: false, value: bytes })) }) },
    };
  }
  return {
    storage: { local: { onChanged: changed, get: () => call("get"), set: (o) => call("set", o), remove: (k) => call("remove", [].concat(k)) } },
    gm: { fetch, call: (name, args) => call(name, ...args), onMenu: menu },
  };
}
