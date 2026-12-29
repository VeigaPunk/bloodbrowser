// Extensions with a panel often wait for clicks on the whole window. An iPhone sends a tap as a click only
// where something on the page itself listens, so while the panel is open everything on it does.
(on) => {
  globalThis.__taps?.abort();
  globalThis.__taps = undefined;
  if (!on) return;
  const stop = globalThis.__taps = new AbortController(), nothing = () => {}, seen = new WeakSet();
  const reach = (root) => {
    if (!root || seen.has(root)) return;
    seen.add(root);
    const one = (e) => {
      e.addEventListener("click", nothing, { signal: stop.signal, passive: true });
      if (e.shadowRoot) reach(e.shadowRoot);
      if (e.localName === "iframe" || e.localName === "frame") {
        const inside = () => { try { reach(e.contentDocument); } catch {} };
        inside();
        e.addEventListener("load", inside, { signal: stop.signal });
      }
    };
    const all = (n) => { if (n.nodeType === 1) one(n); n.querySelectorAll?.("*").forEach(one); };
    all(root);
    const watch = new MutationObserver((l) => { for (const m of l) m.addedNodes.forEach(all); });
    watch.observe(root, { childList: true, subtree: true });
    stop.signal.addEventListener("abort", () => watch.disconnect());
  };
  reach(document);
}
