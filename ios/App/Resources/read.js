// A page as text to keep: Markdown, plain text, its links or its source.
(how) => {
  if (how === "links") return [...document.links].map((a) => `${a.textContent.trim().replace(/\s+/g, " ")}\n${a.href}`).join("\n\n");
  if (how === "html") return document.documentElement.outerHTML;
  if (how === "text") return document.body?.innerText ?? "";
  const skip = /^(script|style|noscript|template|svg|canvas|iframe|button|select|textarea|input|nav|footer|dialog)$/;
  const shown = (e) => { const s = getComputedStyle(e); return s.display !== "none" && s.visibility !== "hidden"; };
  const line = (e) => {
    let out = "";
    for (const n of e.childNodes) {
      if (n.nodeType === 3) { out += n.data.replace(/\s+/g, " "); continue; }
      if (n.nodeType !== 1 || skip.test(n.localName) || !shown(n)) continue;
      const t = n.localName, inner = () => line(n).trim();
      if (t === "br") out += "  \n";
      else if (t === "a" && n.href && inner()) out += `[${inner()}](${n.href})`;
      else if (/^(b|strong)$/.test(t) && inner()) out += `**${inner()}**`;
      else if (/^(i|em)$/.test(t) && inner()) out += `*${inner()}*`;
      else if (/^(code|kbd|samp)$/.test(t)) out += "`" + n.textContent + "`";
      else if (t === "img") out += n.alt || n.src.startsWith("http") ? `![${n.alt}](${n.currentSrc || n.src})` : "";
      else out += line(n);
    }
    return out;
  };
  const blocks = /^(address|article|aside|blockquote|body|center|dd|details|div|dl|dt|fieldset|figcaption|figure|form|h[1-6]|header|hr|li|main|ol|p|pre|section|summary|table|ul)$/;
  const out = [];
  const add = (s, before = "") => { const t = s.trim(); if (t) out.push(t.split("\n").map((l) => before + l).join("\n")); };
  const walk = (e, before, depth) => {
    if (skip.test(e.localName) || !shown(e)) return;
    const t = e.localName;
    if (/^h[1-6]$/.test(t)) return add("#".repeat(+t[1]) + " " + line(e).trim(), before);
    if (t === "pre") return add("```\n" + e.innerText.replace(/\n$/, "") + "\n```", before);
    if (t === "hr") return add("---", before);
    if (t === "table") {
      const rows = [...e.rows].map((r) => [...r.cells].map((c) => line(c).trim().replace(/\s*\n\s*/g, " ").replace(/\|/g, "\\|")));
      if (rows.length && rows[0].length > 1) return add(rows.map((r, i) => `| ${r.join(" | ")} |` + (i ? "" : "\n|" + " --- |".repeat(r.length))).join("\n"), before);
    }
    if (t === "ul" || t === "ol") {
      const items = [];
      [...e.children].forEach((li, i) => {
        if (li.localName !== "li" || !shown(li)) return;
        const at = out.length;
        children(li, "", depth + 1);
        const mark = t === "ol" ? `${i + 1}. ` : "- ";
        const text = out.splice(at).join("\n");
        if (text) items.push(mark + text.split("\n").join("\n" + " ".repeat(mark.length)));
      });
      return add(items.join("\n"), before);
    }
    children(e, t === "blockquote" ? before + "> " : before, depth);
  };
  const children = (e, before, depth) => {
    // What stands in line between two blocks is a paragraph of its own.
    let text = "";
    const flush = () => { add(text, before); text = ""; };
    for (const n of e.childNodes) {
      if (n.nodeType === 1 && (blocks.test(n.localName) || [...n.children].some((c) => blocks.test(c.localName)))) { flush(); walk(n, before, depth); }
      else text += line({ childNodes: [n] });
    }
    flush();
  };
  if (document.body) children(document.body, "", 0);
  const title = document.title.trim();
  return (title && !out.some((b) => b.startsWith("# ")) ? `# ${title}\n\n` : "") + out.join("\n\n") + `\n\n<${location.href}>\n`;
}
