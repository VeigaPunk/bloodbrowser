// The chrome.* API, installed before any script of an extension runs. Runs in extension
// pages and in the isolated world of content scripts, never in the page's own world.
// Everything real happens in the app (ExtensionHost.java): calls go out through the engine's
// binding `__blood`, answers and events come in through `__bloodIn`.
(function (config) {
  "use strict";
  const g = globalThis;
  if (g.__bloodIn || typeof g.__blood !== "function") return;
  if (config.origin && location.origin !== config.origin) return;
  const { id, base, manifest, kind, messages, lang } = config;
  const post = g.__blood.bind(g);
  const json = JSON.stringify;
  const page = kind !== "content";
  const calls = new Map();
  const events = new Map();
  let next = 1;
  let lastError;

  const send = (api, args) => post(json({ id: 0, api, args }));
  function call(api, args) {
    return new Promise((resolve, reject) => {
      const n = next++;
      calls.set(n, { resolve, reject });
      post(json({ id: n, api, args }));
    });
  }

  function withError(message, run) {
    lastError = message == null ? undefined : { message };
    try { return run(); } finally { lastError = undefined; }
  }
  function settle(promise, callback) {
    if (typeof callback !== "function") return promise;
    promise.then((v) => withError(null, () => callback(v)), (e) => withError(e.message, () => callback()));
    return undefined;
  }
  /** An API method: a trailing function is the callback, otherwise it returns a promise. */
  const method = (api, fix) => function (...args) {
    let callback;
    if (typeof args[args.length - 1] === "function") callback = args.pop();
    while (args.length && args[args.length - 1] === undefined) args.pop();
    let promise;
    try { promise = call(api, fix ? fix(args) : args); } catch (e) { promise = Promise.reject(e); }
    return settle(promise, callback);
  };
  const methods = (space, names) => Object.fromEntries(names.split(" ").map((n) => [n, method(`${space}.${n}`)]));

  function event(name) {
    let e = events.get(name);
    if (e) return e.api;
    const list = new Set();
    e = {
      list,
      api: {
        addListener(f) {
          if (typeof f !== "function") throw new TypeError("Expected a listener");
          list.add(f);
          if (list.size === 1) send("_listen", [name, true]);
        },
        removeListener(f) { if (list.delete(f) && !list.size) send("_listen", [name, false]); },
        hasListener: (f) => list.has(f),
        hasListeners: () => list.size > 0,
      },
    };
    events.set(name, e);
    return e.api;
  }
  function fire(name, args) {
    const e = events.get(name);
    if (!e) return;
    for (const f of [...e.list]) { try { f(...args); } catch (x) { report(x); } }
  }
  const report = (x) => setTimeout(() => { throw x; });
  const all = (space, names) => Object.fromEntries(names.split(" ").map((n) => [n, event(`${space}.${n}`)]));

  /* Messages and ports */

  const ports = new Map();
  const portName = () => `${Date.now().toString(36)}-${Math.random().toString(36).slice(2)}`;
  function makePort(key, name, sender) {
    const onMessage = new Set(), onDisconnect = new Set();
    const listeners = (set) => ({
      addListener: (f) => { set.add(f); }, removeListener: (f) => { set.delete(f); },
      hasListener: (f) => set.has(f), hasListeners: () => set.size > 0,
    });
    const port = {
      name, sender,
      postMessage(m) {
        if (!ports.has(key)) throw new Error("Attempting to use a disconnected port object");
        send("_port", [key, m === undefined ? null : m]);
      },
      disconnect() { if (ports.delete(key)) send("_portClose", [key]); },
      onMessage: listeners(onMessage), onDisconnect: listeners(onDisconnect),
    };
    if (!sender) delete port.sender;
    ports.set(key, {
      message(m) { for (const f of [...onMessage]) { try { f(m, port); } catch (x) { report(x); } } },
      close(error) { ports.delete(key); withError(error, () => { for (const f of [...onDisconnect]) { try { f(port); } catch (x) { report(x); } } }); },
    });
    return port;
  }

  /** Runs the listeners for one message; the first answer wins. */
  function receive(token, message, sender) {
    const list = [...(events.get("runtime.onMessage")?.list ?? [])];
    let done = false, waiting = false;
    const answer = (value) => { if (!done) { done = true; send("_reply", [token, true, value === undefined ? null : value]); } };
    for (const f of list) {
      let r;
      try { r = f(message, sender, answer); } catch (x) { report(x); continue; }
      if (r === true) waiting = true;
      else if (r && typeof r.then === "function") {
        waiting = true;
        r.then(answer, (x) => { if (!done) { done = true; send("_reply", [token, true, null, String(x?.message ?? x)]); } });
      }
    }
    if (!done && !waiting) send("_reply", [token, false, null]);
  }

  const runtime = {
    id,
    getURL: (path) => base + (String(path).startsWith("/") ? path : `/${path}`),
    getManifest: () => structuredClone(manifest),
    sendMessage(...args) {
      const callback = typeof args[args.length - 1] === "function" ? args.pop() : undefined;
      // (message), (message, options) or (extensionId, message, options)
      const other = args.length > 1 && typeof args[0] === "string" && !(args.length === 2 && isOptions(args[1]));
      const target = other ? args[0] : id;
      return settle(call("runtime.sendMessage", [target, other ? args[1] : args[0] === undefined ? null : args[0]]), callback);
    },
    connect(a, b) {
      const info = (typeof a === "string" ? b : a) ?? {};
      const key = portName(), port = makePort(key, info.name ?? "");
      send("runtime.connect", [key, info.name ?? ""]);
      return port;
    },
    get lastError() { return lastError; },
    PlatformOs: { ANDROID: "android" },
    OnInstalledReason: { INSTALL: "install", UPDATE: "update" },
    ...all("runtime", "onMessage onConnect"),
  };
  const isOptions = (x) => x && typeof x === "object" && Object.keys(x).every((k) => k === "includeTlsChannelId" || k === "toProxyScript");

  /* Storage */

  function area(name, extra) {
    const f = (n, fix) => method(`storage.${name}.${n}`, fix);
    return {
      get: f("get"), set: f("set"), remove: f("remove"), clear: f("clear"),
      getBytesInUse: f("getBytesInUse"), getKeys: f("getKeys"),
      setAccessLevel: f("setAccessLevel"),
      onChanged: event(`storage.${name}.onChanged`), ...extra,
    };
  }
  const storage = {
    local: area("local", { QUOTA_BYTES: 10485760 }), sync: area("sync", { QUOTA_BYTES: 102400, QUOTA_BYTES_PER_ITEM: 8192 }),
    session: area("session", { QUOTA_BYTES: 10485760 }), managed: area("managed"),
    onChanged: event("storage.onChanged"), AccessLevel: { TRUSTED_CONTEXTS: "TRUSTED_CONTEXTS", TRUSTED_AND_UNTRUSTED_CONTEXTS: "TRUSTED_AND_UNTRUSTED_CONTEXTS" },
  };

  /* i18n */

  const i18n = {
    getMessage(name, subs) {
      if (name === "@@extension_id") return id;
      if (name === "@@ui_locale") return lang.replace("-", "_");
      const m = messages[String(name).toLowerCase()];
      if (!m) return "";
      const list = subs == null ? [] : Array.isArray(subs) ? subs : [subs];
      const put = (text) => text.replace(/\$(\$|\d)/g, (_, d) => (d === "$" ? "$" : String(list[d - 1] ?? "")));
      return put(m.message.replace(/\$([a-z0-9_@]+)\$/gi, (all, key) => {
        const p = m.placeholders?.[key.toLowerCase()];
        return p ? p.content : all;
      }));
    },
    getUILanguage: () => lang,
    getAcceptLanguages: (cb) => settle(Promise.resolve([lang]), cb),
    detectLanguage: (_, cb) => settle(Promise.resolve({ isReliable: false, languages: [] }), cb),
  };

  const chrome = { runtime, storage, i18n };
  const permitted = (name) => config.permissions.includes(name);

  if (page) {
    Object.assign(runtime, {
      ...methods("runtime", "openOptionsPage getPlatformInfo setUninstallURL requestUpdateCheck getContexts"),
      reload: () => send("runtime.reload", []),
      getBackgroundPage: (cb) => settle(Promise.resolve(null), cb),
      ...all("runtime", "onInstalled onStartup onSuspend onSuspendCanceled onUpdateAvailable onMessageExternal onConnectExternal"),
    });
    const connectTab = (tabId, info = {}) => {
      const key = portName(), port = makePort(key, info.name ?? "");
      send("tabs.connect", [key, tabId, info.name ?? "", info.frameId ?? null]);
      return port;
    };
    chrome.tabs = {
      ...methods("tabs", "query get getCurrent create update remove reload duplicate captureVisibleTab goBack goForward insertCSS removeCSS detectLanguage getZoom setZoom move"),
      executeScript(...args) {
        const callback = typeof args[args.length - 1] === "function" ? args.pop() : undefined;
        return settle(call("tabs.executeScript", typeof args[0] === "number" ? args : [null, args[0]]), callback);
      },
      sendMessage(tabId, message, options, callback) {
        if (typeof options === "function") { callback = options; options = undefined; }
        return settle(call("tabs.sendMessage", [tabId, message === undefined ? null : message, options ?? {}]), callback);
      },
      connect: connectTab, TAB_ID_NONE: -1, TabStatus: { LOADING: "loading", COMPLETE: "complete", UNLOADED: "unloaded" },
      ...all("tabs", "onCreated onUpdated onActivated onRemoved onMoved onReplaced onAttached onDetached onHighlighted onZoomChange"),
    };
    chrome.windows = {
      ...methods("windows", "get getCurrent getLastFocused getAll create update remove"),
      WINDOW_ID_NONE: -1, WINDOW_ID_CURRENT: -2, ...all("windows", "onCreated onRemoved onFocusChanged onBoundsChanged"),
    };
    const action = {
      ...methods("action", "setBadgeText getBadgeText setBadgeBackgroundColor getBadgeBackgroundColor setBadgeTextColor getBadgeTextColor setTitle getTitle setPopup getPopup enable disable isEnabled openPopup getUserSettings"),
      setIcon: method("action.setIcon", (args) => [{ ...args[0], imageData: undefined }]),
      ...all("action", "onClicked onUserSettingsChanged"),
    };
    chrome[manifest.manifest_version === 2 ? "browserAction" : "action"] = action;
    if (manifest.page_action) chrome.pageAction = { ...action, show: method("action.enable"), hide: method("action.disable") };
    chrome.permissions = { ...methods("permissions", "contains getAll request remove"), ...all("permissions", "onAdded onRemoved") };
    chrome.extension = {
      getURL: runtime.getURL, inIncognitoContext: false, getViews: () => [g], getBackgroundPage: () => null,
      isAllowedIncognitoAccess: (cb) => settle(Promise.resolve(false), cb), isAllowedFileSchemeAccess: (cb) => settle(Promise.resolve(false), cb),
    };
    chrome.commands = { ...methods("commands", "getAll"), ...all("commands", "onCommand") };
    if (manifest.manifest_version === 3 && permitted("scripting")) {
      const inject = (args) => {
        const { func, function: old, ...rest } = args[0] ?? {};
        const f = func ?? old;
        return [f ? { ...rest, func: String(f), args: rest.args ?? [] } : rest];
      };
      chrome.scripting = {
        executeScript: method("scripting.executeScript", inject),
        ...methods("scripting", "insertCSS removeCSS registerContentScripts getRegisteredContentScripts unregisterContentScripts updateContentScripts"),
        ExecutionWorld: { ISOLATED: "ISOLATED", MAIN: "MAIN" },
      };
    }
    if (permitted("contextMenus") || permitted("menus")) {
      const clicks = new Map();
      const menus = {
        create(properties, callback) {
          const { onclick, ...item } = properties;
          item.id ??= portName();
          if (onclick) clicks.set(String(item.id), onclick);
          settle(call("contextMenus.create", [item]), callback ?? (() => { if (lastError) report(new Error(lastError.message)); }));
          return item.id;
        },
        update: method("contextMenus.update", ([key, p]) => [key, { ...p, onclick: undefined }]),
        ...methods("contextMenus", "remove removeAll"),
        onClicked: event("contextMenus.onClicked"),
        ContextType: Object.fromEntries("all page frame selection link editable image video audio action".split(" ").map((n) => [n.toUpperCase(), n])),
        ItemType: { NORMAL: "normal", CHECKBOX: "checkbox", RADIO: "radio", SEPARATOR: "separator" },
        ACTION_MENU_TOP_LEVEL_LIMIT: 6,
      };
      event("contextMenus.onClicked").addListener((info, tab) => clicks.get(String(info.menuItemId))?.(info, tab));
      chrome.contextMenus = menus;
      if (config.firefox) chrome.menus = menus;
    }
    if (permitted("sidePanel") || manifest.side_panel) {
      chrome.sidePanel = { ...methods("sidePanel", "open close setOptions getOptions setPanelBehavior getPanelBehavior"), ...all("sidePanel", "onOpened onClosed") };
    }
    if (manifest.sidebar_action && !chrome.sidePanel) {
      chrome.sidebarAction = { ...methods("sidebarAction", "open close toggle isOpen setPanel getPanel setTitle getTitle setIcon") };
    }
    if (permitted("alarms")) {
      chrome.alarms = {
        create(name, info) {
          if (typeof name !== "string") { info = name; name = ""; }
          return call("alarms.create", [name, info ?? {}]);
        },
        ...methods("alarms", "get getAll clear clearAll"), ...all("alarms", "onAlarm"),
      };
    }
    if (permitted("notifications")) {
      chrome.notifications = {
        create(...args) {
          const callback = typeof args[args.length - 1] === "function" ? args.pop() : undefined;
          if (typeof args[0] !== "string") args.unshift("");
          return settle(call("notifications.create", args), callback);
        },
        ...methods("notifications", "update clear getAll getPermissionLevel"),
        ...all("notifications", "onClicked onClosed onButtonClicked onPermissionLevelChanged"),
      };
    }
    if (permitted("offscreen")) {
      chrome.offscreen = {
        ...methods("offscreen", "createDocument closeDocument hasDocument"),
        Reason: Object.fromEntries("TESTING AUDIO_PLAYBACK IFRAME_SCRIPTING DOM_SCRAPING BLOBS DOM_PARSER USER_MEDIA DISPLAY_MEDIA WEB_RTC CLIPBOARD LOCAL_STORAGE WORKERS BATTERY_STATUS MATCH_MEDIA GEOLOCATION".split(" ").map((n) => [n, n])),
      };
    }
    if (permitted("cookies")) chrome.cookies = { ...methods("cookies", "get getAll set remove getAllCookieStores"), ...all("cookies", "onChanged") };
    if (permitted("downloads")) chrome.downloads = { ...methods("downloads", "download search cancel erase"), ...all("downloads", "onCreated onChanged onErased") };
    if (permitted("webNavigation")) {
      chrome.webNavigation = { ...methods("webNavigation", "getFrame getAllFrames"), ...all("webNavigation", "onBeforeNavigate onCommitted onDOMContentLoaded onCompleted onErrorOccurred onHistoryStateUpdated onReferenceFragmentUpdated onCreatedNavigationTarget") };
    }
    // Asked for and not here. The app says so where it lists what an extension can do; the names
    // exist all the same, so that an extension which reads them at its start goes on with the rest.
    // Their events never happen and their calls fail with a reason.
    const absent = {
      webRequest: ["handlerBehaviorChanged", "onBeforeRequest onBeforeSendHeaders onSendHeaders onHeadersReceived onAuthRequired onResponseStarted onBeforeRedirect onCompleted onErrorOccurred"],
      declarativeNetRequest: ["updateDynamicRules getDynamicRules updateSessionRules getSessionRules updateEnabledRulesets getEnabledRulesets updateStaticRules getAvailableStaticRuleCount getMatchedRules isRegexSupported setExtensionActionOptions testMatchOutcome", "onRuleMatchedDebug"],
      idle: ["queryState setDetectionInterval getAutoLockDelay", "onStateChanged"],
      history: ["search getVisits addUrl deleteUrl deleteRange deleteAll", "onVisited onVisitRemoved"],
      bookmarks: ["get getChildren getRecent getTree getSubTree search create move update remove removeTree", "onCreated onRemoved onChanged onMoved onChildrenReordered onImportBegan onImportEnded"],
      topSites: ["get", ""],
      management: ["getSelf getAll get setEnabled uninstallSelf getPermissionWarningByManifest", "onInstalled onUninstalled onEnabled onDisabled"],
      identity: ["getAuthToken launchWebAuthFlow getProfileUserInfo removeCachedAuthToken clearAllCachedAuthTokens", "onSignInChanged"],
      tts: ["speak stop pause resume isSpeaking getVoices", ""],
      sessions: ["getRecentlyClosed getDevices restore", "onChanged"],
      browsingData: ["remove removeCache removeCookies removeHistory removeLocalStorage settings", ""],
      tabGroups: ["get query update move", "onCreated onUpdated onRemoved onMoved"],
      proxy: ["", "onProxyError"],
      privacy: ["", ""],
      webAuthenticationProxy: ["", ""],
      pageCapture: ["saveAsMHTML", ""],
      tabCapture: ["capture getMediaStreamId getCapturedTabs", "onStatusChanged"],
      desktopCapture: ["chooseDesktopMedia cancelChooseDesktopMedia", ""],
      power: ["requestKeepAwake releaseKeepAwake", ""],
      system: ["", ""],
      fontSettings: ["getFont setFont clearFont getFontList", "onFontChanged"],
      userScripts: ["register getScripts unregister update configureWorld", ""],
    };
    const asked = (space) => config.permissions.some((p) => p === space || p.startsWith(space + ".") || (space === "webRequest" || space === "declarativeNetRequest") && p.startsWith(space));
    for (const [space, [calls, happenings]] of Object.entries(absent)) {
      if (chrome[space] || !asked(space)) continue;
      chrome[space] = { ...(calls ? methods(space, calls) : {}), ...(happenings ? all(space, happenings) : {}) };
    }
    if (manifest.omnibox && !chrome.omnibox) {
      chrome.omnibox = { setDefaultSuggestion() {}, ...all("omnibox", "onInputStarted onInputChanged onInputEntered onInputCancelled onDeleteSuggestion") };
    }
    if (config.firefox) runtime.getBrowserInfo = () => Promise.resolve({ name: "Blood Browser", vendor: "Blood", version: config.version, buildID: "0" });
  }

  g.chrome = chrome;
  if (config.firefox) g.browser = chrome;

  /* What the app sends */

  const fetches = new Map();
  Object.defineProperty(g, "__bloodIn", {
    value(m) {
      if (m.re) {
        const c = calls.get(m.re);
        if (!c) return;
        calls.delete(m.re);
        if (m.error != null) c.reject(new Error(m.error)); else c.resolve(m.value === null ? undefined : m.value);
      } else if (m.ev === "message") receive(m.token, m.message, m.sender);
      else if (m.ev === "connect") {
        const port = makePort(m.key, m.name, m.sender);
        fire("runtime.onConnect", [port]);
      } else if (m.ev === "port") ports.get(m.key)?.message(m.message);
      else if (m.ev === "portClose") ports.get(m.key)?.close(m.error);
      else if (m.ev === "fetch") fetches.get(m.key)?.(m);
      else fire(m.ev, m.args);
    },
  });

  /* fetch with host permissions: the engine applies CORS to every page, so the app makes the
     request when the manifest allows the host. */

  const bytesToBase64 = (bytes) => {
    let s = "";
    for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode(...bytes.subarray(i, i + 0x8000));
    return btoa(s);
  };
  const base64ToBytes = (text) => Uint8Array.from(atob(text), (c) => c.charCodeAt(0));

  if (config.script || (page && config.hosts.length)) {
    const native = g.fetch.bind(g);
    const allowed = (url) => /^https?:$/.test(url.protocol) && url.origin !== location.origin
      && config.hosts.some((h) => new RegExp(h).test(url.href.split("#")[0]));
    const bridged = async function fetch(input, init) {
      const request = new Request(input, init);
      if (!config.script && !allowed(new URL(request.url))) return native(input, init);
      const signal = init?.signal ?? request.signal;
      const aborted = () => signal.reason ?? new DOMException("The operation was aborted.", "AbortError");
      if (signal?.aborted) throw aborted();
      const body = /^(GET|HEAD)$/.test(request.method) ? null : bytesToBase64(new Uint8Array(await request.arrayBuffer()));
      const key = portName();
      return new Promise((resolve, reject) => {
        let out, started = false;
        const end = () => { fetches.delete(key); signal?.removeEventListener("abort", abort); };
        const abort = () => { send("_fetchStop", [key]); end(); if (started) { try { out.error(aborted()); } catch {} } else reject(aborted()); };
        signal?.addEventListener("abort", abort);
        const stream = new ReadableStream({ start(c) { out = c; }, cancel() { send("_fetchStop", [key]); end(); } });
        fetches.set(key, (m) => {
          if (m.error != null) { end(); const x = new TypeError("Failed to fetch"); if (started) out.error(x); else reject(x); return; }
          if (m.status) {
            started = true;
            const empty = request.method === "HEAD" || [101, 204, 205, 304].includes(m.status);
            const response = new Response(empty ? null : stream, { status: m.status, statusText: m.statusText, headers: m.headers });
            Object.defineProperty(response, "url", { value: m.url });
            resolve(response);
          }
          if (m.data) out.enqueue(base64ToBytes(m.data));
          if (m.done) { end(); try { out.close(); } catch {} }
        });
        send("_fetch", [key, { url: request.url, method: request.method, headers: config.script ? [...new Map([...request.headers, ...Object.entries(init?.headers ?? {}).map(([k, v]) => [k.toLowerCase(), String(v)])])] : [...request.headers], body, credentials: request.credentials, redirect: request.redirect }]);
      });
    };
    // A user script asks for it by name; an extension's page finds it in place of its own.
    if (config.script) chrome.gm = { fetch: bridged, call, onMenu: event("gm.onMenu") };
    else g.fetch = bridged;
  }

  if (kind === "background") {
    // A service worker's globals that make sense in a page.
    g.importScripts ??= () => {};
    g.skipWaiting ??= () => Promise.resolve();
    g.clients ??= { claim: () => Promise.resolve(), matchAll: () => Promise.resolve([]), openWindow: (url) => chrome.tabs.create({ url }) };
    addEventListener("load", () => send("_ready", []), { once: true });
  }
})
