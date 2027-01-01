package com.leviknet.vpn.corehost;

import android.os.ParcelFileDescriptor;

/**
 * Main-process callback invoked synchronously by an isolated CoreHostService process
 * before any outbound transport socket connects.
 */
interface ICoreSocketProtector {
    /**
     * Protects and binds the duplicated socket descriptor to the active physical network.
     * Both sides close their respective ParcelFileDescriptor instances after this call.
     */
    boolean protectAndBindFd(String sessionId, in ParcelFileDescriptor socketFd, boolean alternate);
    oneway void turboActive(String sessionId, boolean active);
}
