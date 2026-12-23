// Copyright (C) 2026 AERA Recovery Project contributors
// SPDX-License-Identifier: Apache-2.0
//
// Neo 8 (icnss2, WCN7750) version of AERA's OnePlus 15 helper,
// wifi/aera_wlan_mac.c in android_device_oneplus_infiniti-AERA (f7fca59).
//
// The WLAN driver asks the modem's device management service (DMS) for its MAC
// address and waits 200 x 50 ms for that service, twice per start. The modem
// does not run in recovery, so the service never appears.
//
// Changes from the original: this version never supplies an address. It answers
// "MAC not provisioned", the DMS error the driver has its own branch for. The
// driver then uses the same fallback address as after the timeouts, only at
// once. That also avoids the byte-order trap of the original: the stock OnePlus
// module copies the address reversed, unlike its published source.

#include <errno.h>
#include <libqrtr.h>
#include <logging.h>
#include <poll.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define DMS_SERVICE 2
#define DMS_VERSION 1
#define DMS_GET_MAC 0x005c
#define DMS_DEVICE_WLAN 0
// DMS_MAC_NOT_PROVISIONED in the driver (icnss2/qmi.c).
#define DMS_NOT_PROVISIONED 16

struct mac_request { int32_t device; };
struct mac_response { struct qmi_response_type_v01 result; };

static struct qmi_elem_info request_elements[] = {
    { QMI_SIGNED_4_BYTE_ENUM, 1, sizeof(int32_t), NO_ARRAY, 1,
      offsetof(struct mac_request, device), NULL },
    { .data_type = QMI_EOTI },
};
static struct qmi_elem_info response_elements[] = {
    { QMI_STRUCT, 1, sizeof(struct qmi_response_type_v01), NO_ARRAY, 2,
      offsetof(struct mac_response, result), qmi_response_type_v01_ei },
    { .data_type = QMI_EOTI },
};

static volatile sig_atomic_t stopping;

static void stop_service(int signal_number) {
    (void)signal_number;
    stopping = 1;
}

// Uptime makes the lines comparable with the Wi-Fi scripts and dmesg.
__attribute__((format(printf, 1, 2)))
static void report(const char *format, ...) {
    char text[160];
    struct timespec now = {0};
    va_list args;
    va_start(args, format);
    vsnprintf(text, sizeof(text), format, args);
    va_end(args);
    clock_gettime(CLOCK_BOOTTIME, &now);
    fprintf(stderr, "Neo8 WLAN MAC (uptime %lld.%02lds): %s\n",
            (long long)now.tv_sec, now.tv_nsec / 10000000, text);
}

static int respond(int socket_fd, struct qrtr_packet *packet) {
    unsigned int message;
    if (packet->data_len < 7 || qmi_decode_header(packet, &message) < 0) return 0;
    // This answers one WLAN question; it is not a modem-management service.
    if (message != DMS_GET_MAC) return 0;
    struct mac_request request = { .device = -1 };
    unsigned int transaction;
    if (qmi_decode_message(&request, &transaction, packet, QMI_REQUEST,
                           DMS_GET_MAC, request_elements) < 0) return 0;
    struct mac_response response = {0};
    response.result.result = QMI_RESULT_FAILURE_V01;
    response.result.error = request.device == DMS_DEVICE_WLAN ?
                            DMS_NOT_PROVISIONED : QMI_ERR_NOT_SUPPORTED_V01;
    DEFINE_QRTR_PACKET(reply, 64);
    ssize_t length = qmi_encode_message(&reply, QMI_RESPONSE, DMS_GET_MAC,
                                        transaction, &response, response_elements);
    if (length < 0) return -1;
    int result = qrtr_sendto(socket_fd, packet->node, packet->port, reply.data,
                             (unsigned int)length);
    report("%s address request from %u:%u, answer: error %u%s",
           request.device == DMS_DEVICE_WLAN ? "WLAN" : "other",
           packet->node, packet->port, response.result.error,
           result < 0 ? " (send failed)" : "");
    return result;
}

static bool is_dms_server(const struct qrtr_packet *packet) {
    return packet->type == QRTR_TYPE_NEW_SERVER && packet->service == DMS_SERVICE &&
           packet->version == DMS_VERSION && packet->port;
}

int main(void) {
    qlog_setup("neo8-wlan-mac", false);
    int socket_fd = -1;
    // The QRTR family is registered in first-stage init; allow for a late start.
    for (int attempt = 0; attempt < 20; ++attempt) {
        socket_fd = qrtr_open(0);
        if (socket_fd >= 0) break;
        usleep(100000);
    }
    if (socket_fd < 0) return 1;
    if (qrtr_new_lookup(socket_fd, DMS_SERVICE, DMS_VERSION, 0) < 0) {
        qrtr_close(socket_fd);
        return 1;
    }
    // Never replace a real DMS provider already advertised by the platform.
    bool real_provider = false;
    while (qrtr_poll(socket_fd, 100) > 0) {
        char buffer[256];
        struct sockaddr_qrtr peer;
        socklen_t peer_size = sizeof(peer);
        ssize_t length = recvfrom(socket_fd, buffer, sizeof(buffer), 0,
                                  (struct sockaddr *)&peer, &peer_size);
        if (length < 0) break;
        struct qrtr_packet packet = {0};
        if (qrtr_decode(&packet, buffer, (size_t)length, &peer) < 0) continue;
        if (is_dms_server(&packet)) real_provider = true;
        // An empty NEW_SERVER marks the end of the known servers.
        if (packet.type == QRTR_TYPE_NEW_SERVER && !packet.port) break;
    }
    if (real_provider) {
        report("the modem service is available; not needed");
        qrtr_close(socket_fd);
        return 0;
    }
    if (qrtr_new_server(socket_fd, DMS_SERVICE, DMS_VERSION, 0) < 0) {
        qrtr_close(socket_fd);
        return 1;
    }
    struct sockaddr_qrtr local;
    socklen_t local_size = sizeof(local);
    if (getsockname(socket_fd, (struct sockaddr *)&local, &local_size) < 0) {
        qrtr_close(socket_fd);
        return 1;
    }
    signal(SIGTERM, stop_service);
    signal(SIGINT, stop_service);
    report("ready on %u:%u", local.sq_node, local.sq_port);
    while (!stopping) {
        if (qrtr_poll(socket_fd, 500) <= 0) continue;
        char buffer[256];
        struct sockaddr_qrtr peer;
        socklen_t peer_size = sizeof(peer);
        ssize_t length = recvfrom(socket_fd, buffer, sizeof(buffer), 0,
                                  (struct sockaddr *)&peer, &peer_size);
        if (length < 0) continue;
        struct qrtr_packet packet = {0};
        if (qrtr_decode(&packet, buffer, (size_t)length, &peer) < 0) continue;
        if (is_dms_server(&packet) &&
            (packet.node != local.sq_node || packet.port != local.sq_port)) {
            report("the modem service appeared on %u:%u", packet.node, packet.port);
            break;
        }
        if (packet.type == QRTR_TYPE_DATA) respond(socket_fd, &packet);
    }
    qrtr_remove_server(socket_fd, DMS_SERVICE, DMS_VERSION, 0);
    qrtr_close(socket_fd);
    report("stopped");
    return 0;
}
