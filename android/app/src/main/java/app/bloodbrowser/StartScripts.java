package app.bloodbrowser;

import android.webkit.WebView;

import org.chromium.support_lib_boundary.ScriptHandlerBoundaryInterface;
import org.chromium.support_lib_boundary.WebViewProviderBoundaryInterface;
import org.chromium.support_lib_boundary.WebViewProviderFactoryBoundaryInterface;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

/**
 * Runs scripts in a WebView's pages before the pages' own. The framework has no call for it;
 * WebView offers it to apps through interfaces it finds by name, which is all that
 * androidx.webkit does as well. Without that library the app builds with nothing but an SDK.
 */
final class StartScripts {
    private StartScripts() {}

    private static <T> T as(Class<T> type, InvocationHandler h) {
        return type.cast(Proxy.newProxyInstance(StartScripts.class.getClassLoader(), new Class<?>[] {type}, h));
    }

    /** Adds a script to every page of a view; run the answer to take it away. Null if this WebView is too old. */
    static Runnable add(WebView view, String script) {
        try {
            Method create = Class.forName("org.chromium.support_lib_glue.SupportLibReflectionUtil", false, WebView.getWebViewClassLoader()).getDeclaredMethod("createWebViewProviderFactory");
            WebViewProviderFactoryBoundaryInterface factory = as(WebViewProviderFactoryBoundaryInterface.class, (InvocationHandler) create.invoke(null));
            if (!List.of(factory.getSupportedFeatures()).contains("DOCUMENT_START_SCRIPT:1")) return null;
            WebViewProviderBoundaryInterface provider = as(WebViewProviderBoundaryInterface.class, factory.createWebView(view));
            return as(ScriptHandlerBoundaryInterface.class, provider.addDocumentStartJavaScript(script, new String[] {"*"}))::remove;
        } catch (ClassNotFoundException | NoSuchMethodException | IllegalAccessException | InvocationTargetException e) {
            return null;
        }
    }
}
