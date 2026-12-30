package app.bloodbrowser;

import java.io.File;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

import app.bloodbrowser.core.Browser;
import app.bloodbrowser.core.Extension;
import app.bloodbrowser.core.ExtensionPage;
import app.bloodbrowser.core.Session;
import app.bloodbrowser.core.Tab;

/** Passes the browser's news to the screen that is there, on the main thread. */
final class Relay implements Browser.Listener {
    volatile MainActivity screen;

    private void tell(Consumer<MainActivity> news) {
        App.MAIN.post(() -> {
            MainActivity s = screen;
            if (s != null) news.accept(s);
        });
    }

    /** Questions need an answer even when nobody is there to give one. */
    private void ask(Consumer<MainActivity> question, Runnable nobody) {
        App.MAIN.post(() -> {
            MainActivity s = screen;
            if (s != null) question.accept(s);
            else nobody.run();
        });
    }

    public void tabsChanged() { tell(MainActivity::tabsChanged); }
    public void tabChanged(Tab tab) { tell(s -> s.tabChanged(tab)); }
    public void pageShown(ExtensionPage page) { tell(s -> s.pageShown(page)); }
    public void extensionsChanged() { tell(MainActivity::extensionsChanged); }
    public void actionChanged(Extension e) { tell(MainActivity::actionChanged); }
    public void ask(Extension e, List<String> wants, Consumer<Boolean> answer) { ask(s -> s.askPermission(e, wants, answer), () -> answer.accept(false)); }
    public void notify(Extension e, String id, String title, String text) { tell(s -> s.notifyFrom(e, id, title, text)); }
    public void dialog(Session p, String type, String message, String text, BiConsumer<Boolean, String> answer) { ask(s -> s.pageDialog(p, type, message, text, answer), () -> answer.accept(false, "")); }
    public void chooseFiles(Session p, boolean several, Consumer<List<String>> answer) { ask(s -> s.chooseFiles(p, several, answer), () -> answer.accept(List.of())); }
    public void downloaded(String name, File file) { tell(s -> s.downloaded(name, file)); }
    public void copy(String text) { tell(s -> s.copy(text)); }
    public void restarted() { tell(s -> s.toast("The engine stopped and was started again")); }
}
