package com.leviknet.vpn.corehost;

/**
 * Callback from an isolated CoreHostService process to the owning main-process controller.
 */
interface ICoreSessionCallback {
    oneway void onTerminalFailure(String sessionId, String errorCode);
}
