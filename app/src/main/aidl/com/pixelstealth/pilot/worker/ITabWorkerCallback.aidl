package com.pixelstealth.pilot.worker;

oneway interface ITabWorkerCallback {
    void onStateChanged(int tabIndex, String status, String detail);
    void onLog(int tabIndex, String tag, String message);
    void onUrlChanged(int tabIndex, String currentUrl);
}
