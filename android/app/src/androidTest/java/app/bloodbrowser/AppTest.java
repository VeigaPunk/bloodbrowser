package app.bloodbrowser;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.BySelector;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.FixMethodOrder;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestName;
import org.junit.runner.RunWith;
import org.junit.runners.MethodSorters;

import java.io.File;
import java.io.InputStream;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import app.bloodbrowser.core.Extension;
import app.bloodbrowser.core.Tab;

/** Uses the app as a person would, on a real Android. Each test starts from a new tab. */
@RunWith(AndroidJUnit4.class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
public class AppTest {
    private static final String LOG = "BloodTest";
    private static Site site;
    private static File shots;
    private final Instrumentation in = InstrumentationRegistry.getInstrumentation();
    private final UiDevice d = UiDevice.getInstance(in);
    private final App app = App.of(in.getTargetContext());
    @Rule public final TestName name = new TestName();

    @BeforeClass
    public static void open() throws Exception {
        Instrumentation in = InstrumentationRegistry.getInstrumentation();
        site = new Site();
        site.page("/", "<title>Fixture</title><body style='font:18px sans-serif'><h1>Hello from the fixture</h1><p id=word>Extraordinary</p><p><a href=/two>Second page</a></p>"
                + "<input id=f placeholder=Name style='font-size:18px'><p id=said></p><div style='height:3000px;background:linear-gradient(#fff,#b1102b)'></div><p id=end>The end</p>"
                + "<script>f.oninput=()=>said.textContent='Typed: '+f.value;f.onkeydown=e=>{if(e.key==='Enter')document.title='Entered '+f.value}</script>");
        site.page("/two", "<title>Second</title><h1>Two</h1><p style='color:#336699'>Colored</p>");
        site.page("/video", "<title>A clip</title><video id=v src=/clip.webm controls loop playsinline style='width:100%'></video><p>Tap to play</p><script>onclick=()=>v.play()</script>");
        try (InputStream clip = in.getContext().getAssets().open("clip.webm")) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            android.os.FileUtils.copy(clip, out);
            site.files.put("/clip.webm", out.toByteArray());
        }
        // Inside the app, where a computer gets at them on every Android: adb shell run-as.
        shots = new File(in.getTargetContext().getFilesDir(), "shots");
        shots.mkdirs();
        shell("pm grant app.bloodbrowser android.permission.POST_NOTIFICATIONS");
    }

    private static String shell(String command) throws Exception {
        try (InputStream i = new ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().getUiAutomation().executeShellCommand(command))) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            android.os.FileUtils.copy(i, out);
            return out.toString();
        }
    }

    @Before
    public void front() throws Exception {
        in.getTargetContext().startActivity(new Intent(in.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        app.start().get(40, TimeUnit.SECONDS);
        get(app.browser.open("about:blank", true));
        // An emulator's own apps sometimes hang, and Android asks about them over everything else.
        for (int i = 0; i < 3 && !d.wait(Until.hasObject(By.desc("Address")), 5000); i++) {
            UiObject2 wait = d.findObject(By.text("Wait"));
            if (wait != null) wait.click();
        }
        assertNotNull("the toolbar", d.wait(Until.findObject(By.desc("Address")), 15000));
        // Android's opening picture can still lie over the app, and it takes the taps meant for what is under it.
        for (int i = 0; i < 25 && shell("dumpsys window windows").contains("Splash Screen app.bloodbrowser"); i++) Thread.sleep(200);
    }

    @After
    public void picture() throws Exception {
        shot(name.getMethodName() + "-end");
    }

    private void shot(String as) {
        d.waitForIdle(1500);
        // A sheet that was just asked for is still on its way up.
        android.os.SystemClock.sleep(600);
        d.takeScreenshot(new File(shots, as + ".png"));
    }

    private static <T> T get(CompletableFuture<T> f) throws Exception {
        return f.get(60, TimeUnit.SECONDS);
    }

    private static void until(String what, int seconds, Callable<Boolean> is) throws Exception {
        long end = System.nanoTime() + seconds * 1_000_000_000L;
        while (System.nanoTime() < end) {
            if (is.call()) return;
            Thread.sleep(200);
        }
        throw new AssertionError("Waited " + seconds + " s for " + what);
    }

    private UiObject2 find(BySelector by) {
        UiObject2 o = d.wait(Until.findObject(by), 20000);
        assertNotNull("On the screen: " + by, o);
        return o;
    }

    private void tap(BySelector by) {
        find(by).click();
        d.waitForIdle(800);
    }

    /** Taps what opens something, again if an emulator swallowed the tap, and gives what opened. */
    private UiObject2 opens(BySelector button, BySelector opened) {
        for (int i = 0; i < 3; i++) {
            UiObject2 b = i == 0 ? find(button) : d.findObject(button);
            if (b != null) b.click();
            UiObject2 o = d.wait(Until.findObject(opened), 6000);
            if (o != null) return o;
            Log.i(LOG, "tapped " + button + " again");
        }
        return find(opened);
    }

    private Tab tab() throws Exception {
        return get(app.browser.active());
    }

    /** Types an address where a person would. */
    private void go(String address) throws Exception {
        // A tap that an emulator swallowed while a tab was opening is made again.
        for (int i = 0; i < 3; i++) {
            tap(By.desc("Address"));
            if (d.wait(Until.hasObject(By.clazz("android.widget.EditText")), 6000)) break;
            Log.i(LOG, "the address field didn't open at try " + (i + 1));
        }
        find(By.clazz("android.widget.EditText")).setText(address);
        d.pressEnter();
        try {
            until(address, 45, () -> tab().url().startsWith("http") && !tab().loading() && !tab().title().startsWith("http"));
        } catch (AssertionError e) {
            throw new AssertionError(e.getMessage() + ": at " + tab().url() + ", title " + tab().title() + (tab().loading() ? ", loading" : "") + (tab().isChromium() ? ", in Chromium" : ""));
        }
        Thread.sleep(500);
    }

    private String text() throws Exception {
        return get(tab().read("text"));
    }

    private Extension install(String from) throws Exception {
        opens(By.text("Add an extension"), By.clazz("android.widget.EditText")).setText(from);
        shot(from.replaceAll(".*/", "") + "-1-add");
        tap(By.text("Get it"));
        find(By.text("Install this?"));
        Thread.sleep(400);
        shot(from.replaceAll(".*/", "") + "-2-ask");
        int before = get(app.browser.extensions.list()).size();
        tap(By.text("Install"));
        until("the extension", 20, () -> get(app.browser.extensions.list()).size() > before);
        Extension e = get(app.browser.extensions.list()).get(before);
        Thread.sleep(600);
        shot(from.replaceAll(".*/", "") + "-3-installed");
        Log.i(LOG, "installed " + e.name() + " " + e.version());
        return e;
    }

    private void press(String extension) throws Exception {
        tap(By.desc("Extensions and scripts"));
        tap(By.text(extension));
        Thread.sleep(1500);
    }

    @Test
    public void a1_browses() throws Exception {
        shot("start");
        go(site.url("/"));
        assertEquals("Fixture", tab().title());
        assertTrue(text().contains("Hello from the fixture"));
        until("a picture", 10, () -> app.relay.screen.page.hasPicture());
        PageView p = app.relay.screen.page;
        // Typing: the field is under the heading, two paragraphs down.
        org.json.JSONObject at = null;
        int y = 0;
        while (y < 700 && (at = get(tab().at(60, y))).optBoolean("field") == false) y += 6;
        assertTrue("the field is found", at.optBoolean("field"));
        int[] where = new int[2];
        p.getLocationOnScreen(where);
        d.click(where[0] + (int) p.screenX(60), where[1] + (int) p.screenY(y + 4));
        until("the keyboard", 10, () -> p.typing());
        Thread.sleep(1500);
        shot("keyboard");
        shell("input text Punk");
        until("the text", 10, () -> text().contains("Typed: Punk"));
        shell("input keyevent 67");
        until("a letter gone", 10, () -> text().contains("Typed: Pun") && !text().contains("Typed: Punk"));
        shell("input keyevent 66");
        until("Enter", 10, () -> tab().title().equals("Entered Pun"));
        if (p.typing()) d.pressBack();
        Thread.sleep(800);
        org.json.JSONObject before = get(tab().at(60, 40));
        d.swipe(d.getDisplayWidth() / 2, d.getDisplayHeight() * 2 / 3, d.getDisplayWidth() / 2, d.getDisplayHeight() / 4, 12);
        until("scrolling", 10, () -> !get(tab().at(60, 40)).toString().equals(before.toString()));
        shot("scrolled");
    }

    @Test
    public void a2_opensTheWeb() throws Exception {
        go("example.com");
        assertEquals("the certificate and the name are found: " + tab().error(), "Example Domain", tab().title());
        AtomicReference<String> zone = new AtomicReference<>();
        zone.set(java.util.TimeZone.getDefault().getID());
        Log.i(LOG, "zone " + zone.get());
        shot("web");
        go("https://en.m.wikipedia.org/wiki/Android_(operating_system)");
        shot("wikipedia");
        assertTrue(get(tab().read("markdown")).contains("Android"));
        d.pressBack();
        until("going back", 20, () -> tab().url().contains("example.com"));
    }

    @Test
    public void a3_selects() throws Exception {
        go(site.url("/"));
        PageView p = app.relay.screen.page;
        int y = 0;
        while (y < 400 && !get(tab().selectWord(40, y)).optString("text").equals("Extraordinary")) y += 5;
        // A point between two lines selects the nearer one; a finger has to be on the word itself.
        int to = y;
        while (to < 400 && get(tab().selectWord(40, to + 5)).optString("text").equals("Extraordinary")) to += 5;
        y = (y + to) / 2 - 3;
        tab().clearSelection();
        int[] where = new int[2];
        p.getLocationOnScreen(where);
        int sx = where[0] + (int) p.screenX(40), sy = where[1] + (int) p.screenY(y + 3);
        d.swipe(sx, sy, sx, sy, 200);
        Log.i(LOG, "long press at " + sx + "," + sy + ", the word is " + y + " down the page");
        find(By.text("Copy"));
        shot("selection");
        tap(By.text("Copy"));
    }

    @Test
    public void b1_searchxxt() throws Exception {
        Extension e = install("VeigaPunk/searchxxt");
        go(site.url("/"));
        press(e.name());
        until("the panel", 15, () -> find(By.desc("Close")) != null);
        Thread.sleep(2500);
        shot("searchxxt-4-panel");
    }

    @Test
    public void b2_rosebuttonxxt() throws Exception {
        Extension e = install("VeigaPunk/rosebuttonxxt");
        go(site.url("/two"));
        press(e.name());
        until("the badge", 20, () -> !e.badge(tab().id).isEmpty());
        Log.i(LOG, "badge " + e.badge(tab().id));
        Thread.sleep(1500);
        shot("rosebuttonxxt-4-on");
    }

    @Test
    public void b3_amazingAmazon() throws Exception {
        install("VeigaPunk/amazing-amazon");
        // A book, since books are what it is for.
        go("https://www.amazon.com/dp/0131103628");
        String[] page = {""};
        try {
            until("its buttons", 25, () -> (page[0] = text()).contains("LibGen Search"));
        } catch (AssertionError e) {
            Log.i(LOG, "amazon without the buttons: " + tab().title() + " | " + page[0].replaceAll("\\s+", " ").substring(0, Math.min(300, page[0].replaceAll("\\s+", " ").length())));
            shot("amazing-amazon-4-page");
            org.junit.Assume.assumeFalse("Amazon asks this computer whether it is a robot", page[0].matches("(?s).*(not a robot|characters you see|Continue shopping|automated access).*"));
            throw e;
        }
        Log.i(LOG, "amazon " + tab().title() + ": LibGen Search is on the page");
        get(tab().find("LibGen Search", false));
        Thread.sleep(1500);
        shot("amazing-amazon-4-page");
    }

    @Test
    public void b4_plainScript() throws Exception {
        site.page("/tint.user.js", "");
        site.files.put("/tint.user.js", "// ==UserScript==\n// @name Tint\n// @match http://127.0.0.1/*\n// @grant none\n// ==/UserScript==\ndocument.body.append('Tinted by a script');".getBytes());
        install(site.url("/tint.user.js"));
        go(site.url("/two"));
        until("the script's text", 10, () -> text().contains("Tinted by a script"));
    }

    /** The Chromium view of the tab in front. Views are made on the main thread only. */
    private WebTab web() throws Exception {
        Tab t = tab();
        WebTab[] w = new WebTab[1];
        in.runOnMainSync(() -> w[0] = app.webTab(t));
        Log.i(LOG, "chromium tab prefers dark: " + inPage(w[0], "matchMedia('(prefers-color-scheme: dark)').matches"));
        return w[0];
    }

    private String inPage(WebTab w, String js) throws Exception {
        CompletableFuture<String> f = new CompletableFuture<>();
        App.MAIN.post(() -> w.view.evaluateJavascript(js, f::complete));
        return f.get(20, TimeUnit.SECONDS);
    }

    private double time(WebTab w) throws Exception {
        String s = inPage(w, "(document.querySelector('video')||{}).currentTime");
        return s == null || s.equals("null") ? -1 : Double.parseDouble(s);
    }

    /** Leaves the app, waits, and tells whether the video went on, stopped for the button and went on again. */
    private void playsOn(WebTab w, String as) throws Exception {
        until("the service", 15, PlayService::isOn);
        d.pressHome();
        Thread.sleep(3000);
        double a = time(w);
        Thread.sleep(10000);
        double b = time(w);
        Log.i(LOG, as + " in the background " + a + " to " + b);
        d.openNotification();
        Thread.sleep(1500);
        shot(as + "-notification");
        d.pressBack();
        assertTrue("it played on: " + a + " to " + b, b - a > 7);
        App.MAIN.post(() -> w.hold(true));
        Thread.sleep(2000);
        double c = time(w);
        Thread.sleep(3000);
        double e = time(w);
        Log.i(LOG, as + " paused at " + c + ", " + e);
        assertTrue("it paused: " + c + " to " + e, Math.abs(e - c) < 0.5);
        App.MAIN.post(() -> w.hold(false));
        Thread.sleep(5000);
        double f = time(w);
        Log.i(LOG, as + " plays again " + f);
        assertTrue("it plays again: " + e + " to " + f, f - e > 1.5);
    }

    @Test
    public void c1_playsInTheBackground() throws Exception {
        go(site.url("/video"));
        tab().setChromium(true);
        until("a Chromium tab", 20, () -> tab().isChromium() && "A clip".equals(tab().title()));
        WebTab w = web();
        Thread.sleep(1500);
        int[] where = new int[2];
        w.view.getLocationOnScreen(where);
        d.click(where[0] + w.view.getWidth() / 2, where[1] + w.view.getHeight() / 2);
        try {
            until("the clip after a tap", 6, () -> time(w) > 0.3);
        } catch (AssertionError e) {
            // A slow emulator makes a long press of a tap.
            Log.i(LOG, "the tap didn't start the clip; started without it");
            d.click(where[0] + 20, where[1] + w.view.getHeight() - 20);
            inPage(w, "document.querySelector('video').play()&&1");
        }
        until("the clip", 20, () -> time(w) > 1);
        shot("clip");
        playsOn(w, "clip");
    }

    /** Needs YouTube to serve a data center, which it may not. */
    @Test
    public void c2_youtube() throws Exception {
        install("https://raw.githubusercontent.com/AdguardTeam/userscripts/47921c64d49d1f7cf2c6d2b2ad7ae64f0ab34d2a/youtubeBackgroundPlay/youtube-background-play.user.js");
        try {
            go("https://m.youtube.com/watch?v=aqz-KE-bpKQ");
        } catch (AssertionError e) {
            // Google sometimes turns a data center away before YouTube is even reached.
            org.junit.Assume.assumeFalse("Google turns this computer away before YouTube", tab().url().contains("google.com/sorry"));
            throw e;
        }
        until("YouTube in Chromium", 20, () -> tab().isChromium());
        WebTab w = web();
        Thread.sleep(8000);
        shot("youtube-page");
        Log.i(LOG, "youtube script " + inPage(w, "String(Object.getOwnPropertyDescriptor(document,'hidden')||Object.getOwnPropertyDescriptor(Document.prototype,'hidden').get)"));
        assertTrue("the script is at work in the page", "true".equals(inPage(w, "!!Object.getOwnPropertyDescriptor(document,'hidden')")));
        d.pressHome();
        Thread.sleep(2500);
        String away = inPage(w, "document.hidden+' '+document.visibilityState");
        Log.i(LOG, "youtube, with the app left: " + away);
        assertEquals("the page isn't told that it is out of sight", "\"false visible\"", away);
        in.getTargetContext().startActivity(new Intent(in.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Thread.sleep(1500);
        boolean wall = "true".equals(inPage(w, "/not a bot/i.test(document.body.innerText)"));
        Log.i(LOG, "youtube asks this computer to sign in: " + wall);
        org.junit.Assume.assumeFalse("YouTube plays nothing for a data center without a sign-in", wall);
        if (time(w) < 0.5) d.click(d.getDisplayWidth() / 2, d.getDisplayHeight() / 4);
        until("the video", 60, () -> time(w) > 2);
        shot("youtube-plays");
        playsOn(w, "youtube");
    }

    @Test
    public void d1_menusOpen() throws Exception {
        go(site.url("/"));
        tap(By.desc("Menu"));
        shot("menu");
        tap(By.text("Save or read this page"));
        shot("page-tools");
        tap(By.text("Read as Markdown"));
        find(By.textContains("# Hello from the fixture"));
        shot("markdown");
        d.pressBack();
        tap(By.desc("Extensions and scripts"));
        shot("extensions");
        d.pressBack();
        tap(By.descContains("tab"));
        shot("tabs");
        d.pressBack();
        tap(By.desc("Menu"));
        tap(By.text("Settings"));
        shot("settings");
    }

    /** Leaves agent access on, for the check from the computer that follows. */
    @Test
    public void e1_agentAccess() throws Exception {
        tap(By.desc("Menu"));
        tap(By.text("Agent access"));
        tap(By.text("Let a computer use a browser here"));
        until("agent access", 15, () -> app.agent.isOn());
        Thread.sleep(1500);
        shot("agent");
        Log.i("BloodAgent", app.agent.token());
        if ("true".equals(InstrumentationRegistry.getArguments().getString("wait"))) {
            File done = new File(shots, "done");
            until("the computer", 150, done::exists);
        }
    }
}
