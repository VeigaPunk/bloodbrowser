# Blood Browser for Android

[Blood Browser](https://github.com/context-dot-dev/blood-browser), a 26 MB browser engine written
for agents, as a browser for your phone. With tabs, a keyboard, text selection and downloads, and
with **extensions and userscripts** you can add from a link or a file.

![The start page, the searchxxt panel, Amazing Amazon on a book's page and a clip playing with the app left](docs/screens.jpg)

## Install

Download [blood-browser-0.1.0.apk](https://github.com/VeigaPunk/bloodbrowser/releases/latest/download/blood-browser-0.1.0.apk)
from [Releases](https://github.com/VeigaPunk/bloodbrowser/releases/latest) on the phone and open it. Android asks once whether the app you downloaded it with may install
apps. It needs Android 11 or later. [The notes](docs/releases/0.1.0.md) say what was tested and
carry the file's checksum.

## Extensions and scripts

Tap the puzzle piece, then **Add from a link** or **Add from a file**. It takes

- a page of the Chrome Web Store, Edge Add-ons or Firefox Add-ons
- a GitHub repository, as a link or just `owner/repository`
- a script's page on Greasy Fork
- a `.crx`, `.xpi`, `.zip` or `.js` file, also from a file manager or a share sheet

You see what it may do and which of its parts aren't available here before you install it. Scripts
can be plain JavaScript or userscripts with a header; the common `GM_` functions are there. You can
also type one in the app.

## Video

The engine has no video and no sound. YouTube and other video sites open in a tab of Android's own
Chromium (System WebView) in the same app, and any other page can be moved there from the menu.
These tabs keep playing when you leave the app, with a pause button in the notification. Scripts
that need no `GM_` functions run in them. Extensions don't.

## Agents

**Menu › Agent access** starts a second, separate engine without your tabs, sign-ins or
extensions. It listens on the phone itself only and wants a key that is new each time. Connect the
phone by USB and forward the ports; the app shows the commands with the key filled in:

```sh
adb forward tcp:9222 tcp:9222   # DevTools protocol
adb forward tcp:9223 tcp:9223   # MCP
```

```js
import { chromium } from 'bloodwright-core';
const browser = await chromium.launch({ cdpUrl: 'ws://127.0.0.1:9222/?token=KEY' });
```

The menu also reads a page as Markdown or text and saves it as a PDF or a picture.

## iPhone and iPad

`ios/` is the same browser for iOS 18.4 and later, as an IPA you sideload with SideStore, AltStore or
Sideloadly. A free Apple ID signs it for seven days at a time. It installs extensions and scripts from the
same places, shows popups and side panels, and saves pages as Markdown, PDF or a picture. What differs:

- iOS doesn't let an app start the Blood engine's programs, so pages are shown by WebKit, which is part
  of iOS. Extensions run on WebKit's own support for them.
- There is no agent access.
- An extension's entries for selected text don't show in the menu that iOS puts up over a selection.
- A sideloaded app can't be made the default browser.

`ios/tools` packages and checks the IPA; `.github/workflows/ios.yml` builds it on a Mac and tests it in a
simulator. It has not been tried on a real iPhone yet.

## Good to know

- 64-bit ARM or x86. Every change is tested on emulators of Android 11 and 14: browsing, text
  selection, installing from GitHub, extensions with popups and panels, scripts, playing on in the
  background, and Bloodwright and MCP from a computer.
- The app is dark unless you choose otherwise in **Menu › Settings › Colors**. Pages that have
  dark colors of their own show them; a page that has none is left as its author made it.
- The engine is young. Pages that need parts of the web it doesn't have look wrong or don't work;
  open those in Chromium from the menu. Its authors say that its TLS code is unaudited and that its
  page processes are not a security sandbox. Android's app sandbox is still around all of it.
- Not every extension API is there. The install screen names the ones an extension asks for in
  vain. Extensions that block requests can't do so.

## Build

```sh
engine/fetch.sh                             # the engine and its C library, checked and patched
gradle -p android assembleRelease           # Gradle 8.10, an Android SDK
```

Or without Gradle: `android/build.sh`, whose first lines say what it needs. Tests: `core/test.sh`
runs the browser core on Linux, `android/test.sh` the app on a connected device or emulator.

`engine/` has the few changes that let the Linux program run inside an Android app: a loader found
by a relative name, and a small library that answers the system calls Android refuses. `core/` is
the browser in plain Java: tabs, extensions, scripts. `android/` is what you touch.

## Licenses

This app is MIT. Blood Browser is MIT, © its authors. The app carries the GNU C Library 2.39 from
Ubuntu, LGPL 2.1; `engine/fetch.sh` names its source and patches it in the open, and you can put
your own build in its place. All texts are in the app under **Settings › Licenses**. This is not
an official app of Blood Browser or context.dev.
