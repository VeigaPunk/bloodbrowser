package org.chromium.support_lib_boundary;

import android.webkit.WebView;

import java.lang.reflect.InvocationHandler;

/** Part of what Android System WebView offers to apps; it finds these by name. See StartScripts. */
public interface WebViewProviderFactoryBoundaryInterface {
    InvocationHandler createWebView(WebView view);

    String[] getSupportedFeatures();

    InvocationHandler getWebkitToCompatConverter();
}
