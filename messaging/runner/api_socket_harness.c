// api_socket_harness: api_socket.h with a stand-in for the messaging library, for tests on a
// computer (test_api_socket.py, and the app's tests/messaging_socket_test.py). Not shipped.
//
//   api_socket_harness <socket path>          serve until killed; prints "ready" once listening
//   api_socket_harness --check <socket path>  only try to open the socket; exit 0 if it opened
//
// The stand-in: subscribe works except for topics containing "/fail/"; send returns request ids
// req-1, req-2, ... and, 50 ms later, reports the message propagated and sent and delivers it back
// as received (a node that is subscribed to its own topic); a send to a topic containing "fail" is
// reported as an error instead, with a message that needs escaping. connection status: "Connected".
// A line "inject <topic> <base64 payload>" on stdin delivers that message as received (another
// sender), for the app's own tests; "big <count> <payload bytes> <topic>" delivers that many messages
// with payloads of that size (base64 "A"s) and then prints "injected <count>".
//
// Peers: it starts connected to one peer (PEER_A). Connect fails for an address containing "/fail" (with
// a reason that needs escaping) and otherwise "connects" every address that ends in /p2p/<id>. Its
// peer list also holds entries the socket must drop (an id with a quote, an id outside base58, an
// address with an escape). The peer gate fails for the id PEER_REJECT; mode "all" drops unlisted
// peers. stdin "peers-fail 1" / "peers-fail 0" makes the peer list fail ("peers-fail 2": a cut-off answer); "gate?" prints "gate <json>",
// the last JSON the gate was given.
//
//   api_socket_harness --config <config.json>   exit 0 if the runner would take the config, 4 if not
#include "api_socket.h"

#include <signal.h>
#include <time.h>

static int g_next = 0;
static pthread_mutex_t g_mu = PTHREAD_MUTEX_INITIALIZER;
#define PEER_A "16Uiu2HAmTestPeerA111111111111111111111111111111111"
#define PEER_REJECT "16Uiu2HAmReject"
#define MAX_PEERS 32
static char *g_peer_id[MAX_PEERS], *g_peer_addr[MAX_PEERS];
static int g_npeers = 0, g_peers_fail = 0;
static char *g_gate = NULL;

static int st_subscribe(const char *topic, char **err) {
    if (strstr(topic, "/fail/")) { *err = strdup("stand-in: \"no\" to this topic"); return -1; }
    return 0;
}
static int st_unsubscribe(const char *topic, char **err) { (void)topic; (void)err; return 0; }
static char *st_status(void) { return strdup("Connected"); }
static void st_log(const char *line) { fprintf(stderr, "[harness] %s\n", line); }

typedef struct { int n; char *json; } later_t;

static void emit(const char *name, const char *json) { api_on_event(name, json, strlen(json)); }

static void *later(void *arg) {
    later_t *l = arg;
    struct timespec ts = {0, 50 * 1000000L};
    nanosleep(&ts, NULL);
    char *payload = api_json_str(l->json, strlen(l->json), "payload");
    char *topic = api_json_str(l->json, strlen(l->json), "contentTopic");
    char ev[8192];
    if (topic && strstr(topic, "fail")) {
        snprintf(ev, sizeof ev, "{\"eventType\":\"message_error\",\"requestId\":\"req-%d\",\"messageHash\":\"0x%064d\",\"error\":\"stand-in: \\\"bad\\\" \\\\ thing\"}", l->n, l->n);
        emit("onMessageError", ev);
    } else {
        snprintf(ev, sizeof ev, "{\"eventType\":\"message_propagated\",\"requestId\":\"req-%d\",\"messageHash\":\"0x%064d\"}", l->n, l->n);
        emit("onMessagePropagated", ev);
        snprintf(ev, sizeof ev, "{\"eventType\":\"message_sent\",\"requestId\":\"req-%d\",\"messageHash\":\"0x%064d\"}", l->n, l->n);
        emit("onMessageSent", ev);
        if (payload && topic) {
            snprintf(ev, sizeof ev, "{\"eventType\":\"message_received\",\"messageHash\":\"0x%064d\",\"message\":{\"payload\":\"%s\","
                     "\"contentTopic\":\"%s\",\"version\":0,\"timestamp\":1700000000000000000,\"ephemeral\":false,\"meta\":\"\",\"proof\":\"\"},"
                     "\"source\":\"live\"}", l->n, payload, topic);
            emit("onMessageReceived", ev);
        }
    }
    free(payload); free(topic); free(l->json); free(l);
    return NULL;
}

static int st_send(const char *json, char **rid, char **err) {
    (void)err;
    pthread_mutex_lock(&g_mu);
    int n = ++g_next;
    pthread_mutex_unlock(&g_mu);
    char buf[32];
    snprintf(buf, sizeof buf, n % 2 ? "req-%d" : "\"req-%d\"", n);   // quoted every other time, as the library may
    *rid = strdup(buf);
    later_t *l = malloc(sizeof *l);
    l->n = n; l->json = strdup(json);
    pthread_t t;
    pthread_create(&t, NULL, later, l);
    pthread_detach(t);
    return 0;
}

static void *stdin_loop(void *arg) {
    (void)arg;
    char line[8192], topic[300], payload[7000];
    static int n = 100000;
    while (fgets(line, sizeof line, stdin)) {
        int count = 0, size = 0, on = 0;
        if (sscanf(line, "peers-fail %d", &on) == 1) {
            pthread_mutex_lock(&g_mu); g_peers_fail = on; pthread_mutex_unlock(&g_mu);
            printf("peers-fail %d\n", on);
            continue;
        }
        if (strncmp(line, "gate?", 5) == 0) {
            pthread_mutex_lock(&g_mu); printf("gate %s\n", g_gate ? g_gate : "-"); pthread_mutex_unlock(&g_mu);
            continue;
        }
        if (sscanf(line, "big %d %d %299s", &count, &size, topic) == 3 && count > 0 && size > 0 && size < 4000000) {
            size_t cap = (size_t)size + 512;
            char *big = malloc(cap);
            for (int i = 0; big && i < count; i++) {
                n++;
                int h = snprintf(big, cap, "{\"eventType\":\"message_received\",\"messageHash\":\"0x%064d\",\"message\":{\"payload\":\"", n);
                memset(big + h, 'A', (size_t)size);
                snprintf(big + h + size, cap - (size_t)h - (size_t)size, "\",\"contentTopic\":\"%s\"},\"source\":\"live\"}", topic);
                emit("onMessageReceived", big);
            }
            free(big);
            printf("injected %d\n", count);
            continue;
        }
        if (sscanf(line, "inject %299s %6999s", topic, payload) != 2) continue;
        char ev[8192];
        n++;
        snprintf(ev, sizeof ev, "{\"eventType\":\"message_received\",\"messageHash\":\"0x%064d\",\"message\":{\"payload\":\"%s\","
                 "\"contentTopic\":\"%s\",\"version\":0,\"timestamp\":1700000000000000000,\"ephemeral\":false,\"meta\":\"\",\"proof\":\"\"},"
                 "\"source\":\"live\"}", n, payload, topic);
        emit("onMessageReceived", ev);
    }
    return NULL;
}


static void add_peer(const char *id, size_t id_n, const char *addr, size_t addr_n) {
    for (int i = 0; i < g_npeers; i++) if (strlen(g_peer_id[i]) == id_n && memcmp(g_peer_id[i], id, id_n) == 0) return;
    if (g_npeers == MAX_PEERS) return;
    g_peer_id[g_npeers] = strndup(id, id_n);
    g_peer_addr[g_npeers] = strndup(addr, addr_n);
    g_npeers++;
}

static char *st_connected_peers(char **err) {
    pthread_mutex_lock(&g_mu);
    if (g_peers_fail == 2) { pthread_mutex_unlock(&g_mu); return strdup("{\"16Uiu2HAmTruncated\":{\"protocols\":[\"/vac"); }
    if (g_peers_fail) { pthread_mutex_unlock(&g_mu); *err = strdup("stand-in: \"peers\" unavailable"); return NULL; }
    api_buf_t b = {0};
    api_puts(&b, "{\"bad\\\"id\":{\"protocols\":[\"/x\"],\"addresses\":[\"/ip4/192.0.2.9/tcp/1\"]},"
                 "\"16Uiu2HAm0OIl\":{\"protocols\":[],\"addresses\":[]}");
    for (int i = 0; i < g_npeers; i++) {
        api_puts(&b, ",\"");
        api_puts(&b, g_peer_id[i]);
        api_puts(&b, "\":{\"protocols\":[\"/vac/waku/relay/2.0.0\",\"/bad\\\"proto\",\"/vac/waku/metadata/1.0.0\"],\"addresses\":[\"/ip4/192.0.2.99/tcp/1\\\"x\",\"");
        api_puts(&b, g_peer_addr[i]);
        api_puts(&b, "\"],\"extra\":{\"n\":[1,2.5,true,null,\"s\"]}}");
    }
    api_puts(&b, ",\"16Uiu2HAmNoAddress11111111111111111111111111111111\":{\"addresses\":[],\"protocols\":[\"/vac/waku/relay/2.0.0\"]}}");
    pthread_mutex_unlock(&g_mu);
    return b.s;
}

static int st_connect(const char *addrs, char **err) {
    if (strstr(addrs, "/fail")) { *err = strdup("stand-in: \"no\" route \\ to host"); return -1; }
    pthread_mutex_lock(&g_mu);
    const char *p = addrs;
    while (*p) {
        const char *e = strchr(p, ',');
        size_t n = e ? (size_t)(e - p) : strlen(p);
        char *a = strndup(p, n);
        char *at = a ? strstr(a, "/p2p/") : NULL;
        if (at && at[5]) add_peer(at + 5, strlen(at + 5), a, (size_t)(at - a));
        free(a);
        if (!e) break;
        p = e + 1;
    }
    pthread_mutex_unlock(&g_mu);
    return 0;
}

static int st_set_peer_gate(const char *json, char **err) {
    pthread_mutex_lock(&g_mu);
    free(g_gate);
    g_gate = strdup(json);
    int fail = strstr(json, "\"" PEER_REJECT "\"") != NULL;
    if (!fail && strncmp(json, "{\"mode\":\"all\",", 14) == 0) {
        for (int i = 0; i < g_npeers;) {
            char q[160];
            snprintf(q, sizeof q, "\"%s\"", g_peer_id[i]);
            if (strstr(json, q)) { i++; continue; }
            free(g_peer_id[i]); free(g_peer_addr[i]);
            g_peer_id[i] = g_peer_id[--g_npeers]; g_peer_addr[i] = g_peer_addr[g_npeers];
        }
    }
    pthread_mutex_unlock(&g_mu);
    if (fail) { *err = strdup("stand-in: invalid peer id '" PEER_REJECT "': \"too short\""); return -1; }
    return 0;
}

static const api_backend_t k_stand_in = {st_subscribe, st_unsubscribe, st_send, st_status, st_log,
                                         st_set_peer_gate, st_connect, st_connected_peers};

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    setvbuf(stdout, NULL, _IOLBF, 0);
    if (argc == 3 && strcmp(argv[1], "--check") == 0) return api_start(argv[2], &k_stand_in) == 0 ? 0 : 3;
    if (argc == 2 && strcmp(argv[1], "--clear-env") == 0) {
        // prints how many were removed, then the variables left that end like the network options
        int removed = api_clear_env();
        printf("removed %d\n", removed);
        extern char **environ;
        for (char **e = environ; *e; e++) if (strstr(*e, "_REST") || strstr(*e, "_METRICS") || strstr(*e, "_WEBSOCKET")) printf("left %s\n", *e);
        return 0;
    }
    if (argc == 3 && strcmp(argv[1], "--config") == 0) {
        FILE *f = fopen(argv[2], "rb");
        static char cfg[65536];
        size_t r = f ? fread(cfg, 1, sizeof cfg - 1, f) : 0;
        if (f) fclose(f);
        cfg[r] = '\0';
        const char *opens = api_config_opens(cfg);
        if (opens) { printf("refused %s\n", opens); return 4; }
        return 0;
    }
    if (argc != 2) { fprintf(stderr, "usage: %s [--check] <socket path>\n", argv[0]); return 2; }
    const char *a = "/ip4/192.0.2.1/tcp/60000";
    add_peer(PEER_A, strlen(PEER_A), a, strlen(a));
    if (api_start(argv[1], &k_stand_in) != 0) return 3;
    printf("ready\n");
    pthread_t t;
    pthread_create(&t, NULL, stdin_loop, NULL);
    pthread_detach(t);
    for (;;) pause();
}
