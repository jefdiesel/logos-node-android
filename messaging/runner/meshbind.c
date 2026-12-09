/*
 * libmeshbind.so: binds the process it is loaded into to one Android network.
 *
 * Why: a Wi-Fi network joined with a WifiNetworkSpecifier (the phone joining another phone's private
 * hotspot) is never Android's default network. Sockets of a process that did not bind to it go to the
 * default network, which on a phone that left its home Wi-Fi is "none": connect() fails with
 * "Network is unreachable" (measured on a Pixel 4a, 2026-12-09). The app binds itself with
 * ConnectivityManager.bindProcessToNetwork, but the blockchain node and the messaging runner are
 * separate processes, and a binding does not survive exec.
 *
 * How: the app starts the node and the runner with LD_PRELOAD=<lib dir>/libmeshbind.so and
 * LOGOS_BIND_NETWORK=<Network.getNetworkHandle()> while joined to a peer hotspot. Before main(), this
 * constructor calls android_setprocnetwork (NDK, API 23) so every later socket of the process uses that
 * network. Without LOGOS_BIND_NETWORK (every other case) it does nothing.
 */
#include <android/log.h>
#include <android/multinetwork.h>
#include <errno.h>
#include <stdlib.h>
#include <string.h>

#define TAG "meshbind"

__attribute__((constructor)) static void meshbind_init(void) {
    const char *s = getenv("LOGOS_BIND_NETWORK");
    if (s == NULL || *s == '\0') return;
    char *end = NULL;
    errno = 0;
    unsigned long long h = strtoull(s, &end, 10);
    if (errno != 0 || end == s || *end != '\0' || h == 0) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "LOGOS_BIND_NETWORK is not a network handle: '%s'", s);
        return;
    }
    if (android_setprocnetwork((net_handle_t)h) != 0) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "android_setprocnetwork(%llu) failed: %s", h, strerror(errno));
        return;
    }
    __android_log_print(ANDROID_LOG_INFO, TAG, "process bound to network handle %llu", h);
}
