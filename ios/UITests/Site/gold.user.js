// ==UserScript==
// @name         Gold
// @namespace    blood-tests
// @version      1.0
// @description  Counts visits and paints the page.
// @match        http://localhost:8765/*
// @grant        GM_getValue
// @grant        GM_setValue
// @grant        GM_addStyle
// @grant        GM_xmlhttpRequest
// @grant        GM_registerMenuCommand
// ==/UserScript==

GM_addStyle("body { background: gold; color: black; }");
const line = document.createElement("p");
document.body.append(line);
const visits = GM_getValue("visits", 0) + 1;
GM_setValue("visits", visits);
GM_xmlhttpRequest({
  url: "/answer.json", responseType: "json",
  onload: (r) => { line.textContent = `Gold visit ${visits}, ${r.status}, ${r.response.word}`; },
  onerror: (r) => { line.textContent = `Gold failed: ${r.error}`; },
});
GM_registerMenuCommand("Start over", () => { GM_setValue("visits", 0); line.textContent = "Gold starts over"; });
