package com.pixelstealth.pilot.worker;

import com.pixelstealth.pilot.worker.ITabWorkerCallback;

interface ITabWorker {
    void registerCallback(ITabWorkerCallback callback);
    void startTask(
        int tabIndex,
        String targetUrl,
        int localProxyPort,
        String sessionId,
        String countryCode,
        String exitIp,
        String timezone,
        String locale,
        String deviceProfileJson,
        String workflowMode,
        String customJs,
        float clickChance,
        int dwellMinSec,
        int dwellMaxSec
    );
    void stopTask();
    void clearSessionData();
    void terminateProcess();
}
