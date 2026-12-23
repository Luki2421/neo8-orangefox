// SPDX-License-Identifier: Apache-2.0
// Host test of neo8_wlan_mac.c: the exact DMS reply bytes and the service's
// decisions. The QRTR socket calls are replaced (--wrap); nothing is sent.
#define main helper_main
#include "neo8_wlan_mac.c"
#undef main
#include <assert.h>

enum kind { SERVER, END_OF_LIST, DATA, SILENCE, TERMINATE };
struct event {
    enum kind kind;
    unsigned int node, port, service, instance;
    unsigned char data[32];
    size_t size;
};
static const struct event *events;
static size_t count, position;
static int opens, open_failures, lookups, registered, removed, closed, sleeps;
static int lookup_result, register_result;
static unsigned char sent[4][64];
static unsigned int sent_size[4], sent_to[4], replies;

int __wrap_qrtr_open(int port) {
    assert(port == 0);
    return ++opens <= open_failures ? -1 : 7;
}
int __wrap_qrtr_new_lookup(int fd, uint32_t service, uint16_t version, uint16_t instance) {
    assert(fd == 7 && service == 2 && version == 1 && instance == 0);
    ++lookups;
    return lookup_result;
}
int __wrap_qrtr_new_server(int fd, uint32_t service, uint16_t version, uint16_t instance) {
    assert(fd == 7 && service == 2 && version == 1 && instance == 0);
    ++registered;
    return register_result;
}
int __wrap_qrtr_remove_server(int fd, uint32_t service, uint16_t version, uint16_t instance) {
    assert(fd == 7 && service == 2 && version == 1 && instance == 0);
    ++removed;
    return 0;
}
void __wrap_qrtr_close(int fd) { assert(fd == 7); ++closed; }
int __wrap_usleep(useconds_t us) { (void)us; ++sleeps; return 0; }
int __wrap_qrtr_poll(int fd, unsigned int ms) {
    assert(fd == 7 && ms <= 500 && position < count);
    if (events[position].kind == SILENCE) { ++position; return 0; }
    if (events[position].kind == TERMINATE) { ++position; raise(SIGTERM); return -1; }
    return 1;
}
ssize_t __wrap_recvfrom(int fd, void *buffer, size_t size, int flags,
                        struct sockaddr *address, socklen_t *address_size) {
    (void)flags;
    assert(fd == 7 && *address_size == sizeof(struct sockaddr_qrtr));
    const struct event *event = &events[position++];
    struct sockaddr_qrtr *peer = (struct sockaddr_qrtr *)address;
    memset(peer, 0, sizeof(*peer));
    peer->sq_family = AF_QIPCRTR;
    if (event->kind == DATA) {
        peer->sq_node = event->node;
        peer->sq_port = event->port;
        assert(event->size <= size);
        memcpy(buffer, event->data, event->size);
        return (ssize_t)event->size;
    }
    struct qrtr_ctrl_pkt packet = {0};
    peer->sq_node = 1;
    peer->sq_port = QRTR_PORT_CTRL;
    packet.cmd = QRTR_TYPE_NEW_SERVER;
    if (event->kind == SERVER) {
        packet.server.service = event->service;
        packet.server.instance = event->instance;
        packet.server.node = event->node;
        packet.server.port = event->port;
    }
    assert(sizeof(packet) <= size);
    memcpy(buffer, &packet, sizeof(packet));
    return sizeof(packet);
}
int __wrap_getsockname(int fd, struct sockaddr *address, socklen_t *size) {
    assert(fd == 7 && *size == sizeof(struct sockaddr_qrtr));
    struct sockaddr_qrtr *local = (struct sockaddr_qrtr *)address;
    memset(local, 0, sizeof(*local));
    local->sq_family = AF_QIPCRTR;
    local->sq_node = 1;
    local->sq_port = 0x4005;
    return 0;
}
int __wrap_qrtr_sendto(int fd, uint32_t node, uint32_t port, const void *data, unsigned int size) {
    assert(fd == 7 && node == 1 && replies < 4 && size <= sizeof(sent[0]));
    memcpy(sent[replies], data, size);
    sent_size[replies] = size;
    sent_to[replies++] = port;
    return 0;
}

static int run(const struct event *list, size_t size) {
    events = list;
    count = size;
    position = 0;
    opens = lookups = registered = removed = closed = sleeps = 0;
    replies = 0;
    stopping = 0;
    const int status = helper_main();
    assert(position == count);
    return status;
}
#define RUN(...) run((const struct event[]){ __VA_ARGS__ }, \
    sizeof((const struct event[]){ __VA_ARGS__ }) / sizeof(struct event))

// Request bytes as the kernel's QMI encoder writes them: type 0, transaction,
// message 0x5c, length 7, TLV 1 with the 32-bit device (0 = WLAN, 1 = Bluetooth).
#define REQUEST(transaction, message, device) \
    { 0, transaction, 0, message, 0, 7, 0, 1, 4, 0, device, 0, 0, 0 }

int main(void) {
    const struct event wlan = { DATA, 1, 0x4001, 0, 0, REQUEST(0x2a, 0x5c, 0), 14 };
    const struct event bluetooth = { DATA, 1, 0x4001, 0, 0, REQUEST(0x2b, 0x5c, 1), 14 };
    const struct event unrelated = { DATA, 1, 0x4002, 0, 0, REQUEST(0x2c, 0x25, 0), 14 };
    const struct event truncated = { DATA, 1, 0x4002, 0, 0, { 0, 1, 0, 0x5c }, 4 };
    const struct event no_device = { DATA, 1, 0x4002, 0, 0, { 0, 1, 0, 0x5c, 0, 9, 0, 1, 4 }, 9 };
    const struct event own = { SERVER, 1, 0x4005, 2, 1, {0}, 0 };
    const struct event modem = { SERVER, 0, 0x10, 2, 1, {0}, 0 };
    const struct event other_service = { SERVER, 5, 0x11, 0x45, 1, {0}, 0 };
    const struct event end = { END_OF_LIST, 0, 0, 0, 0, {0}, 0 };
    const struct event silence = { SILENCE, 0, 0, 0, 0, {0}, 0 };
    const struct event terminate = { TERMINATE, 0, 0, 0, 0, {0}, 0 };

    // No modem: register, answer only the MAC question, unregister on SIGTERM.
    assert(RUN(other_service, end, own, silence, unrelated, truncated, no_device,
               wlan, wlan, bluetooth, terminate) == 0);
    assert(registered == 1 && removed == 1 && closed == 1 && replies == 3);
    // Response 2, same transaction, message 0x5c, length 7, TLV 2: failure, error 16.
    const unsigned char expected[] = { 2, 0x2a, 0, 0x5c, 0, 7, 0, 2, 4, 0, 1, 0, 16, 0 };
    assert(sent_size[0] == sizeof(expected) && !memcmp(sent[0], expected, sizeof(expected)));
    assert(sent_size[1] == sizeof(expected) && !memcmp(sent[1], expected, sizeof(expected)));
    assert(sent_to[0] == 0x4001);
    // Bluetooth asks the same service; that question is "not supported" (94).
    assert(sent[2][1] == 0x2b && sent[2][10] == 1 && sent[2][12] == 94);

    // A real modem service at the start: never register.
    assert(RUN(modem, end) == 0);
    assert(registered == 0 && removed == 0 && closed == 1 && replies == 0);
    // No answer to the lookup at all: register after the short wait.
    assert(RUN(silence, terminate) == 0);
    assert(registered == 1 && removed == 1 && closed == 1);
    // A real modem service later: step back.
    assert(RUN(end, wlan, modem) == 0);
    assert(registered == 1 && removed == 1 && closed == 1 && replies == 1);

    // QRTR appears late, or never.
    open_failures = 3;
    assert(RUN(end, terminate) == 0);
    assert(opens == 4 && sleeps == 3 && registered == 1);
    open_failures = 1000;
    assert(run(NULL, 0) == 1);
    assert(opens == 20 && lookups == 0 && registered == 0 && closed == 0);
    open_failures = 0;
    // Failed lookup or registration ends the helper; the driver only waits again.
    lookup_result = -1;
    assert(run(NULL, 0) == 1 && registered == 0 && closed == 1);
    lookup_result = 0;
    register_result = -1;
    assert(RUN(end) == 1 && registered == 1 && removed == 0 && closed == 1);
    puts("PASS: DMS reply bytes, modem precedence, late QRTR and error exits");
    return 0;
}
