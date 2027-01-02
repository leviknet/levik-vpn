package com.leviknet.vpn.corehost;

import android.os.Bundle;
import com.leviknet.vpn.corehost.ICoreSessionCallback;
import com.leviknet.vpn.corehost.ICoreSocketProtector;

/**
 * Closed Binder control surface for an isolated native transport host process.
 * Carries only validated minimal transport configuration and control signals;
 * user traffic stays on authenticated loopback SOCKS5.
 */
interface ICoreHostService {
    int getHostPid();

    String getLoadedModuleSha256();

    Bundle describeModule(
        String moduleId,
        String libraryPath,
        String expectedSha256,
        int hostApiVersion
    );

    Bundle selfTestModule(
        String moduleId,
        String libraryPath,
        String expectedSha256,
        int hostApiVersion
    );

    Bundle startSession(
        String sessionId,
        String moduleId,
        String libraryPath,
        String expectedSha256,
        int hostApiVersion,
        int configSchema,
        String configJson,
        ICoreSocketProtector protector,
        ICoreSessionCallback callback
    );

    Bundle getStats(String sessionId);

    boolean notifyNetworkChanged(String sessionId);

    boolean notifyWake(String sessionId);

    boolean setPowerMode(String sessionId, int modeFlags);

    boolean stopSession(String sessionId);

    void shutdownProcess();
}
