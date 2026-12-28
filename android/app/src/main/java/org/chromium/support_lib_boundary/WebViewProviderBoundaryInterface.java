package org.chromium.support_lib_boundary;

import java.lang.reflect.InvocationHandler;

/** Part of what Android System WebView offers to apps; it finds these by name. See StartScripts. */
public interface WebViewProviderBoundaryInterface {
    InvocationHandler addDocumentStartJavaScript(String script, String[] origins);
}
