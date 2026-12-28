// Drives the phone's agent browser from a computer: node check.mjs TOKEN [PICTURES_DIR]
import { chromium } from 'bloodwright-core';

const [token, out = '.'] = process.argv.slice(2);
const refused = await fetch('http://127.0.0.1:9222/json/version').then((r) => r.status, (e) => e.message);
console.log('without the key:', refused);
if (refused === 200) throw new Error('It answers without the key');

const browser = await chromium.launch({ cdpUrl: `ws://127.0.0.1:9222/?token=${token}` });
const page = await browser.newPage();
await page.goto(process.env.PAGE ?? 'https://example.com/');
console.log('bloodwright:', page.url(), '|', await page.title());
console.log('its text:', (await page.evaluate(() => document.body.innerText)).slice(0, 200).replace(/\s+/g, ' '));
console.log('its first paragraph:', (await page.locator('p').first().textContent({ timeout: 10000 })).slice(0, 80));
await page.screenshot({ path: `${out}/bloodwright.png` });
await browser.close();

const call = async (method, params, id) => {
  const r = await fetch('http://127.0.0.1:9223/mcp', {
    method: 'POST',
    headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json', accept: 'application/json, text/event-stream', ...(session ? { 'mcp-session-id': session } : {}) },
    body: JSON.stringify({ jsonrpc: '2.0', id, method, params }),
  });
  session ??= r.headers.get('mcp-session-id');
  const text = await r.text();
  if (!r.ok) throw new Error(`${method}: ${r.status} ${text}`);
  return text;
};
let session;
await call('initialize', { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'check', version: '1' } }, 1);
await call('notifications/initialized', {});
const answer = await call('tools/call', { name: 'goto', arguments: { url: process.env.PAGE ?? 'https://example.com/' } }, 2);
console.log('mcp:', answer.slice(0, 300));
if (/"isError":true/.test(answer)) throw new Error('The MCP tool failed');
