package org.chromium.support_lib_boundary;

/** Part of what Android System WebView offers to apps; it finds these by name. See StartScripts. */
public interface WebSettingsBoundaryInterface {
    /** Pages are told that dark is preferred, and are never darkened by the browser. */
    int MEDIA_QUERY_ONLY = 1;

    void setForceDarkBehavior(int behavior);
}
