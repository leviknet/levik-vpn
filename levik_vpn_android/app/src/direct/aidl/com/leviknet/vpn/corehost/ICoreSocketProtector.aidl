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
     * Returns 0 on failure; 1 for other/unknown, 2 for Wi-Fi, 3 for cellular.
     */
    int protectAndBindFd(String sessionId, in ParcelFileDescriptor socketFd, boolean alternate);
    // Order the lease transition before the synchronous bind of the next socket.
    void turboActive(String sessionId, boolean active);
}
