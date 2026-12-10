/*
 * fireimed — FireIME input daemon for Fire TV / Android TV.
 *
 * Runs as the adb "shell" user (started by the phone over ADB on Wi-Fi).
 * Single thread, epoll, no allocations on the hot path:
 *
 *   phone --UDP--> fireimed --/dev/uhid--> kernel HID --> Android input
 *
 * Every phone gets its own virtual Xbox-compatible gamepad (with rumble),
 * keyboard (+consumer keys) and mouse, created lazily on first use.
 *
 * Ports:  41234/udp discovery ("FIREIME?" -> "FIREIME!{json}")
 *         41235/udp input packets
 * MIDI is forwarded to the FireIME app's MidiDeviceService on 127.0.0.1:41238.
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/uhid.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/timerfd.h>
#include <time.h>
#include <unistd.h>

#define DAEMON_VERSION 3
#define PROTO_VERSION 2
#define DISCOVERY_PORT 41234
#define INPUT_PORT 41235
#define MIDI_PORT 41238
#define MAX_CLIENTS 16
#define RELEASE_AFTER_MS 3000
#define DESTROY_AFTER_MS 120000
#define STATE_DIR "/data/local/tmp/fireime"

enum { KIND_PAD = 1, KIND_KB = 2, KIND_MOUSE = 3, KIND_COUNT = 4 };
enum { T_HELLO = 0x01, T_WELCOME = 0x02, T_GAMEPAD = 0x10, T_KEYBOARD = 0x11, T_MOUSE = 0x12,
       T_MIDI = 0x13, T_CONSUMER = 0x14, T_RUMBLE = 0x20, T_PING = 0x30, T_PONG = 0x31, T_BYE = 0x3F };
enum { F_HID = 1, F_MIDI = 2 };

/* Logical gamepad buttons sent by the phone (see protocol Pad object). */
enum { P_A = 1 << 0, P_B = 1 << 1, P_X = 1 << 2, P_Y = 1 << 3, P_L1 = 1 << 4, P_R1 = 1 << 5,
       P_SELECT = 1 << 6, P_START = 1 << 7, P_HOME = 1 << 8, P_L3 = 1 << 9, P_R3 = 1 << 10,
       P_UP = 1 << 11, P_DOWN = 1 << 12, P_LEFT = 1 << 13, P_RIGHT = 1 << 14 };

/* ------------------------------------------------------------------ HID descriptors */

static const uint8_t PAD_DESC[] = {
    0x05, 0x01, 0x09, 0x05, 0xA1, 0x01, 0x85, 0x01,
    0x09, 0x01, 0xA1, 0x00, 0x09, 0x30, 0x09, 0x31, 0x15, 0x00, 0x27, 0xFF, 0xFF, 0x00, 0x00,
    0x95, 0x02, 0x75, 0x10, 0x81, 0x02, 0xC0,
    0x09, 0x01, 0xA1, 0x00, 0x09, 0x32, 0x09, 0x35, 0x15, 0x00, 0x27, 0xFF, 0xFF, 0x00, 0x00,
    0x95, 0x02, 0x75, 0x10, 0x81, 0x02, 0xC0,
    0x05, 0x02, 0x09, 0xC5, 0x15, 0x00, 0x26, 0xFF, 0x03, 0x95, 0x01, 0x75, 0x0A, 0x81, 0x02,
    0x15, 0x00, 0x25, 0x00, 0x75, 0x06, 0x95, 0x01, 0x81, 0x03,
    0x05, 0x02, 0x09, 0xC4, 0x15, 0x00, 0x26, 0xFF, 0x03, 0x95, 0x01, 0x75, 0x0A, 0x81, 0x02,
    0x15, 0x00, 0x25, 0x00, 0x75, 0x06, 0x95, 0x01, 0x81, 0x03,
    0x05, 0x01, 0x09, 0x39, 0x15, 0x01, 0x25, 0x08, 0x35, 0x00, 0x46, 0x3B, 0x01, 0x66, 0x14, 0x00,
    0x75, 0x04, 0x95, 0x01, 0x81, 0x42,
    0x75, 0x04, 0x95, 0x01, 0x15, 0x00, 0x25, 0x00, 0x35, 0x00, 0x45, 0x00, 0x65, 0x00, 0x81, 0x03,
    0x05, 0x09, 0x19, 0x01, 0x29, 0x0F, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x0F, 0x81, 0x02,
    0x15, 0x00, 0x25, 0x00, 0x75, 0x01, 0x95, 0x01, 0x81, 0x03,
    0x05, 0x0C, 0x0A, 0x24, 0x02, 0x15, 0x00, 0x25, 0x01, 0x95, 0x01, 0x75, 0x01, 0x81, 0x02,
    0x15, 0x00, 0x25, 0x00, 0x75, 0x07, 0x95, 0x01, 0x81, 0x03,
    0x05, 0x0F, 0x09, 0x21, 0x85, 0x03, 0xA1, 0x02,
    0x09, 0x97, 0x15, 0x00, 0x25, 0x01, 0x75, 0x04, 0x95, 0x01, 0x91, 0x02,
    0x15, 0x00, 0x25, 0x00, 0x75, 0x04, 0x95, 0x01, 0x91, 0x03,
    0x09, 0x70, 0x15, 0x00, 0x25, 0x64, 0x75, 0x08, 0x95, 0x04, 0x91, 0x02,
    0x09, 0x50, 0x66, 0x01, 0x10, 0x55, 0x0E, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x01, 0x91, 0x02,
    0x09, 0xA7, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x01, 0x91, 0x02,
    0x65, 0x00, 0x55, 0x00,
    0x09, 0x7C, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x75, 0x08, 0x95, 0x01, 0x91, 0x02,
    0xC0, 0xC0,
};

static const uint8_t KB_DESC[] = {
    0x05, 0x01, 0x09, 0x06, 0xA1, 0x01, 0x85, 0x01,
    0x05, 0x07, 0x19, 0xE0, 0x29, 0xE7, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x08, 0x81, 0x02,
    0x95, 0x01, 0x75, 0x08, 0x81, 0x03,
    0x95, 0x05, 0x75, 0x01, 0x05, 0x08, 0x19, 0x01, 0x29, 0x05, 0x91, 0x02,
    0x95, 0x01, 0x75, 0x03, 0x91, 0x03,
    0x95, 0x06, 0x75, 0x08, 0x15, 0x00, 0x26, 0xFF, 0x00, 0x05, 0x07, 0x19, 0x00, 0x29, 0xFF, 0x81, 0x00,
    0xC0,
    0x05, 0x0C, 0x09, 0x01, 0xA1, 0x01, 0x85, 0x02,
    0x15, 0x00, 0x26, 0xFF, 0x03, 0x19, 0x00, 0x2A, 0xFF, 0x03, 0x75, 0x10, 0x95, 0x01, 0x81, 0x00,
    0xC0,
};

static const uint8_t MOUSE_DESC[] = {
    0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x09, 0x01, 0xA1, 0x00,
    0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01, 0x95, 0x05, 0x75, 0x01, 0x81, 0x02,
    0x95, 0x01, 0x75, 0x03, 0x81, 0x03,
    0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x16, 0x01, 0x80, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x02, 0x81, 0x06,
    0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
    0x05, 0x0C, 0x0A, 0x38, 0x02, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06,
    0xC0, 0xC0,
};

/* ------------------------------------------------------------------ state */

typedef struct {
    int fd;            /* /dev/uhid fd, -1 if not created */
    int started;       /* got UHID_START */
    uint8_t last[20];  /* last report, replayed on UHID_START */
    int last_len;
} vdev_t;

typedef struct {
    int used;
    char id[64];
    char name[64];
    int slot;
    uint32_t token;
    struct sockaddr_storage addr;
    socklen_t alen;
    uint16_t last_seq;
    int have_seq;
    int64_t last_seen;
    int released;
    vdev_t dev[KIND_COUNT];
    char via[16];
} client_t;

static client_t clients[MAX_CLIENTS];
static int ep, disc_sock, in_sock, timer_fd;
static char device_name[128] = "Fire TV";
static char server_sid[16] = "000000000000";

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static void logf_(const char *fmt, ...) __attribute__((format(printf, 1, 2)));
static void logf_(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stdout, fmt, ap);
    va_end(ap);
    fputc('\n', stdout);
    fflush(stdout);
}

/* ------------------------------------------------------------------ uhid */

#define EP_KEY(ci, kind) ((uint32_t)(0x10000 | ((ci) << 8) | (kind)))

static int uhid_write(int fd, struct uhid_event *ev, size_t len) {
    ssize_t r = write(fd, ev, len);
    return r < 0 ? -errno : 0;
}

static void dev_create(int ci, int kind) {
    client_t *c = &clients[ci];
    vdev_t *d = &c->dev[kind];
    if (d->fd >= 0) return;
    int fd = open("/dev/uhid", O_RDWR | O_CLOEXEC | O_NONBLOCK);
    if (fd < 0) { logf_("open /dev/uhid: %s", strerror(errno)); return; }
    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_CREATE2;
    const char *label = kind == KIND_PAD ? "Joypad" : kind == KIND_KB ? "Tastiera" : "Mouse";
    snprintf((char *)ev.u.create2.name, sizeof(ev.u.create2.name), "FireIME P%d %s (%s)", c->slot, label, c->name);
    snprintf((char *)ev.u.create2.phys, sizeof(ev.u.create2.phys), "fireime/%d/%d", c->slot, kind);
    snprintf((char *)ev.u.create2.uniq, sizeof(ev.u.create2.uniq), "%s-%d", c->id, kind);
    const uint8_t *desc; size_t dlen;
    if (kind == KIND_PAD) {
        desc = PAD_DESC; dlen = sizeof(PAD_DESC);
        ev.u.create2.bus = 0x05; ev.u.create2.vendor = 0x045E; ev.u.create2.product = 0x02FD; ev.u.create2.version = 0x0903;
    } else if (kind == KIND_KB) {
        desc = KB_DESC; dlen = sizeof(KB_DESC);
        ev.u.create2.bus = 0x03; ev.u.create2.vendor = 0x1209; ev.u.create2.product = 0xF1E0; ev.u.create2.version = 0x0100;
    } else {
        desc = MOUSE_DESC; dlen = sizeof(MOUSE_DESC);
        ev.u.create2.bus = 0x03; ev.u.create2.vendor = 0x1209; ev.u.create2.product = 0xF1E1; ev.u.create2.version = 0x0100;
    }
    ev.u.create2.rd_size = dlen;
    memcpy(ev.u.create2.rd_data, desc, dlen);
    if (uhid_write(fd, &ev, sizeof(ev)) < 0) { logf_("UHID_CREATE2 failed: %s", strerror(errno)); close(fd); return; }
    d->fd = fd; d->started = 0; d->last_len = 0;
    struct epoll_event e = { .events = EPOLLIN, .data.u32 = EP_KEY(ci, kind) };
    epoll_ctl(ep, EPOLL_CTL_ADD, fd, &e);
    logf_("created %s for P%d (%s)", label, c->slot, c->name);
}

static void dev_destroy(client_t *c, int kind) {
    vdev_t *d = &c->dev[kind];
    if (d->fd < 0) return;
    struct uhid_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type = UHID_DESTROY;
    uhid_write(d->fd, &ev, sizeof(ev.type));
    epoll_ctl(ep, EPOLL_CTL_DEL, d->fd, NULL);
    close(d->fd);
    d->fd = -1; d->started = 0; d->last_len = 0;
}

static void dev_input(int ci, int kind, const uint8_t *data, int len) {
    vdev_t *d = &clients[ci].dev[kind];
    if (d->fd < 0) dev_create(ci, kind);
    if (d->fd < 0) return;
    if (len <= (int)sizeof(d->last)) { memcpy(d->last, data, len); d->last_len = len; }
    if (!d->started) return; /* replayed on UHID_START */
    struct uhid_event ev;
    ev.type = UHID_INPUT2;
    ev.u.input2.size = len;
    memcpy(ev.u.input2.data, data, len);
    uhid_write(d->fd, &ev, offsetof(struct uhid_event, u.input2.data) + len);
}

/* ------------------------------------------------------------------ reports */

static inline void put16(uint8_t *p, int v) { p[0] = v & 0xFF; p[1] = (v >> 8) & 0xFF; }
static inline int16_t get16(const uint8_t *p) { return (int16_t)(p[0] | (p[1] << 8)); }
static inline int32_t get32(const uint8_t *p) { return (int32_t)(p[0] | (p[1] << 8) | (p[2] << 16) | ((uint32_t)p[3] << 24)); }
static inline int clampi(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }

static void pad_report(int ci, int buttons, int lx, int ly, int rx, int ry, int lt, int rt) {
    uint8_t r[17] = {0};
    r[0] = 1;
    put16(r + 1, lx + 32768); put16(r + 3, ly + 32768);
    put16(r + 5, rx + 32768); put16(r + 7, ry + 32768);
    put16(r + 9, clampi(lt, 0, 1023)); put16(r + 11, clampi(rt, 0, 1023));
    int up = buttons & P_UP, down = buttons & P_DOWN, left = buttons & P_LEFT, right = buttons & P_RIGHT;
    r[13] = up && right ? 2 : down && right ? 4 : down && left ? 6 : up && left ? 8
          : up ? 1 : right ? 3 : down ? 5 : left ? 7 : 0;
    int bits = 0;
#define MAP(flag, n) if (buttons & (flag)) bits |= 1 << ((n) - 1)
    MAP(P_A, 1); MAP(P_B, 2); MAP(P_X, 4); MAP(P_Y, 5); MAP(P_L1, 7); MAP(P_R1, 8);
    MAP(P_START, 12); MAP(P_HOME, 13); MAP(P_L3, 14); MAP(P_R3, 15);
#undef MAP
    put16(r + 14, bits);
    r[16] = (buttons & P_SELECT) ? 1 : 0;
    dev_input(ci, KIND_PAD, r, sizeof(r));
}

static void release_all(int ci) {
    client_t *c = &clients[ci];
    if (c->dev[KIND_PAD].fd >= 0) pad_report(ci, 0, 0, 0, 0, 0, 0, 0);
    if (c->dev[KIND_KB].fd >= 0) {
        uint8_t k[9] = {1}; dev_input(ci, KIND_KB, k, sizeof(k));
        uint8_t cc[3] = {2}; dev_input(ci, KIND_KB, cc, sizeof(cc));
    }
    if (c->dev[KIND_MOUSE].fd >= 0) { uint8_t m[7] = {0}; dev_input(ci, KIND_MOUSE, m, sizeof(m)); }
    c->released = 1;
}

/* ------------------------------------------------------------------ clients */

static int slot_for(const char *id) {
    /* Persistent slot per phone id: STATE_DIR/slots, lines "id slot". */
    char path[128], line[160], sid[80];
    int s, maxs = 0, used[64] = {0};
    snprintf(path, sizeof(path), "%s/slots", STATE_DIR);
    FILE *f = fopen(path, "r");
    if (f) {
        while (fgets(line, sizeof(line), f)) {
            if (sscanf(line, "%79s %d", sid, &s) == 2) {
                if (!strcmp(sid, id)) { fclose(f); return s; }
                if (s > 0 && s < 64) used[s] = 1;
                if (s > maxs) maxs = s;
            }
        }
        fclose(f);
    }
    for (s = 1; s < 64 && used[s]; s++) {}
    f = fopen(path, "a");
    if (f) { fprintf(f, "%s %d\n", id, s); fclose(f); }
    return s;
}

static int find_client_by_token(uint32_t token) {
    for (int i = 0; i < MAX_CLIENTS; i++) if (clients[i].used && clients[i].token == token) return i;
    return -1;
}

static void send_to(client_t *c, const uint8_t *msg, int len, int copies) {
    uint8_t pkt[256];
    if (len + 8 > (int)sizeof(pkt)) return;
    pkt[0] = 'F'; pkt[1] = PROTO_VERSION; pkt[2] = 0; pkt[3] = 0;
    memcpy(pkt + 4, &c->token, 4);
    memcpy(pkt + 8, msg, len);
    for (int i = 0; i < copies; i++)
        sendto(in_sock, pkt, len + 8, 0, (struct sockaddr *)&c->addr, c->alen);
}

static void send_welcome(client_t *c) {
    uint8_t m[160];
    int n = 0;
    m[n++] = T_WELCOME;
    m[n++] = (uint8_t)c->slot;
    m[n++] = F_HID | F_MIDI;
    int l = strlen(device_name); if (l > 120) l = 120;
    m[n++] = l; memcpy(m + n, device_name, l); n += l;
    send_to(c, m, n, 1);
}

static void read_str(const uint8_t **p, const uint8_t *end, char *out, int outsz) {
    if (*p >= end) { out[0] = 0; return; }
    int l = **p; (*p)++;
    if (*p + l > end) l = end - *p;
    int n = l < outsz - 1 ? l : outsz - 1;
    memcpy(out, *p, n); out[n] = 0;
    *p += l;
}

static void on_hello(const uint8_t *msg, int len, struct sockaddr_storage *from, socklen_t alen) {
    const uint8_t *p = msg + 2, *end = msg + len; /* skip type, version */
    char id[64], name[64];
    read_str(&p, end, id, sizeof(id));
    read_str(&p, end, name, sizeof(name));
    if (!id[0]) return;
    int ci = -1, free_i = -1;
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (clients[i].used && !strcmp(clients[i].id, id)) { ci = i; break; }
        if (!clients[i].used && free_i < 0) free_i = i;
    }
    if (ci < 0) {
        if (free_i < 0) return;
        ci = free_i;
        client_t *c = &clients[ci];
        memset(c, 0, sizeof(*c));
        for (int k = 0; k < KIND_COUNT; k++) c->dev[k].fd = -1;
        c->used = 1;
        snprintf(c->id, sizeof(c->id), "%s", id);
        c->slot = slot_for(id);
        do { c->token = (uint32_t)rand() ^ ((uint32_t)rand() << 16); } while (c->token == 0);
    }
    client_t *c = &clients[ci];
    snprintf(c->name, sizeof(c->name), "%s", name[0] ? name : "Telefono");
    memcpy(&c->addr, from, alen); c->alen = alen;
    c->have_seq = 0;
    c->last_seen = now_ms();
    c->released = 0;
    char ip[64] = "?";
    if (from->ss_family == AF_INET) inet_ntop(AF_INET, &((struct sockaddr_in *)from)->sin_addr, ip, sizeof(ip));
    snprintf(c->via, sizeof(c->via), "%s", strcmp(ip, "127.0.0.1") ? "Wi-Fi" : "Bluetooth");
    logf_("hello '%s' P%d via %s %s", c->name, c->slot, c->via, ip);
    send_welcome(c);
}

static void on_message(int ci, const uint8_t *m, int len) {
    client_t *c = &clients[ci];
    switch (m[0]) {
    case T_GAMEPAD:
        if (len >= 17) pad_report(ci, get32(m + 1), get16(m + 5), get16(m + 7), get16(m + 9), get16(m + 11),
                                  get16(m + 13), get16(m + 15));
        break;
    case T_KEYBOARD:
        if (len >= 8) { uint8_t r[9] = {1, m[1], 0}; memcpy(r + 3, m + 2, 6); dev_input(ci, KIND_KB, r, 9); }
        break;
    case T_CONSUMER:
        if (len >= 3) { uint8_t r[3] = {2, m[1], m[2]}; dev_input(ci, KIND_KB, r, 3); }
        break;
    case T_MOUSE:
        if (len >= 8) {
            uint8_t r[7] = { (uint8_t)(m[1] & 0x1F) };
            put16(r + 1, clampi(get16(m + 2), -32767, 32767));
            put16(r + 3, clampi(get16(m + 4), -32767, 32767));
            r[5] = m[6]; r[6] = m[7];
            dev_input(ci, KIND_MOUSE, r, 7);
        }
        break;
    case T_MIDI:
        if (len >= 2 && m[1] > 0 && 2 + m[1] <= len) {
            struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(MIDI_PORT) };
            a.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
            sendto(in_sock, m + 2, m[1], 0, (struct sockaddr *)&a, sizeof(a));
        }
        break;
    case T_PING:
        if (len >= 9) { uint8_t r[9]; memcpy(r, m, 9); r[0] = T_PONG; send_to(c, r, 9, 1); }
        break;
    case T_BYE:
        release_all(ci);
        c->last_seen = now_ms() - RELEASE_AFTER_MS;
        break;
    }
}

static void on_input_packet(void) {
    uint8_t buf[512];
    struct sockaddr_storage from;
    socklen_t alen = sizeof(from);
    for (;;) {
        ssize_t n = recvfrom(in_sock, buf, sizeof(buf), MSG_DONTWAIT, (struct sockaddr *)&from, &alen);
        if (n < 0) return;
        if (n < 9 || buf[0] != 'F' || buf[1] != PROTO_VERSION) { alen = sizeof(from); continue; }
        uint16_t seq = buf[2] | (buf[3] << 8);
        uint32_t token; memcpy(&token, buf + 4, 4);
        const uint8_t *m = buf + 8; int mlen = n - 8;
        if (m[0] == T_HELLO) { on_hello(m, mlen, &from, alen); alen = sizeof(from); continue; }
        int ci = find_client_by_token(token);
        if (ci < 0) {
            /* Unknown session (daemon restarted): Welcome with player 0 = "say hello again". */
            uint8_t pkt[12] = { 'F', PROTO_VERSION, 0, 0, 0, 0, 0, 0, T_WELCOME, 0, 0, 0 };
            sendto(in_sock, pkt, sizeof(pkt), 0, (struct sockaddr *)&from, alen);
            alen = sizeof(from);
            continue;
        }
        client_t *c = &clients[ci];
        /* Drop duplicates and late (reordered) packets. */
        if (c->have_seq && (int16_t)(seq - c->last_seq) <= 0) { alen = sizeof(from); continue; }
        c->have_seq = 1; c->last_seq = seq;
        c->last_seen = now_ms();
        c->released = 0;
        if (alen != c->alen || memcmp(&from, &c->addr, alen)) { memcpy(&c->addr, &from, alen); c->alen = alen; }
        on_message(ci, m, mlen);
        alen = sizeof(from);
    }
}

/* ------------------------------------------------------------------ uhid events */

static void on_uhid_event(int ci, int kind) {
    client_t *c = &clients[ci];
    vdev_t *d = &c->dev[kind];
    struct uhid_event ev;
    for (;;) {
        ssize_t n = read(d->fd, &ev, sizeof(ev));
        if (n <= 0) return;
        switch (ev.type) {
        case UHID_START:
            d->started = 1;
            if (d->last_len > 0) {
                struct uhid_event in;
                in.type = UHID_INPUT2;
                in.u.input2.size = d->last_len;
                memcpy(in.u.input2.data, d->last, d->last_len);
                uhid_write(d->fd, &in, offsetof(struct uhid_event, u.input2.data) + d->last_len);
            }
            break;
        case UHID_STOP:
            d->started = 0;
            break;
        case UHID_OUTPUT:
            /* Xbox One S rumble report: id 3, enable, magnitude[LT,RT,strong,weak], ... */
            if (kind == KIND_PAD && ev.u.output.size >= 6 && ev.u.output.data[0] == 3) {
                uint8_t r[3] = { T_RUMBLE, ev.u.output.data[4], ev.u.output.data[5] };
                if (r[1] > 100) r[1] = 100;
                if (r[2] > 100) r[2] = 100;
                send_to(c, r, 3, 2);
            }
            break;
        case UHID_GET_REPORT: {
            struct uhid_event rep;
            memset(&rep, 0, sizeof(rep));
            rep.type = UHID_GET_REPORT_REPLY;
            rep.u.get_report_reply.id = ev.u.get_report.id;
            rep.u.get_report_reply.err = EIO;
            uhid_write(d->fd, &rep, sizeof(rep));
            break;
        }
        case UHID_SET_REPORT: {
            struct uhid_event rep;
            memset(&rep, 0, sizeof(rep));
            rep.type = UHID_SET_REPORT_REPLY;
            rep.u.set_report_reply.id = ev.u.set_report.id;
            rep.u.set_report_reply.err = 0;
            uhid_write(d->fd, &rep, sizeof(rep));
            break;
        }
        default:
            break;
        }
    }
}

/* ------------------------------------------------------------------ discovery */

static void json_escape(const char *in, char *out, int outsz) {
    int j = 0;
    for (int i = 0; in[i] && j < outsz - 7; i++) {
        unsigned char ch = in[i];
        if (ch == '"' || ch == '\\') { out[j++] = '\\'; out[j++] = ch; }
        else if (ch < 0x20) { j += snprintf(out + j, outsz - j, "\\u%04x", ch); }
        else out[j++] = ch;
    }
    out[j] = 0;
}

static void on_discovery(void) {
    uint8_t buf[64];
    struct sockaddr_storage from;
    socklen_t alen = sizeof(from);
    for (;;) {
        ssize_t n = recvfrom(disc_sock, buf, sizeof(buf), MSG_DONTWAIT, (struct sockaddr *)&from, &alen);
        if (n < 0) return;
        /* Wi-Fi turned off in the TV app: quit (only from the TV itself). Virtual devices go with us. */
        if (n >= 12 && !memcmp(buf, "FIREIME-QUIT", 12) && from.ss_family == AF_INET &&
            ((struct sockaddr_in *)&from)->sin_addr.s_addr == htonl(INADDR_LOOPBACK)) {
            logf_("quit requested by the TV app (Wi-Fi disabled)");
            exit(0);
        }
        if (n >= 8 && !memcmp(buf, "FIREIME?", 8)) {
            char name[256], players[1024] = "", reply[1600];
            json_escape(device_name, name, sizeof(name));
            int pl = 0;
            for (int i = 0; i < MAX_CLIENTS; i++) {
                client_t *c = &clients[i];
                if (!c->used) continue;
                char cn[128]; json_escape(c->name, cn, sizeof(cn));
                int online = now_ms() - c->last_seen < RELEASE_AFTER_MS;
                pl += snprintf(players + pl, sizeof(players) - pl, "%s{\"slot\":%d,\"name\":\"%s\",\"via\":\"%s\",\"on\":%s}",
                               pl ? "," : "", c->slot, cn, c->via, online ? "true" : "false");
                if (pl >= (int)sizeof(players) - 1) break;
            }
            int len = snprintf(reply, sizeof(reply),
                               "FIREIME!{\"sid\":\"%s\",\"name\":\"%s\",\"port\":%d,\"ver\":%d,\"dv\":%d,\"hid\":true,\"players\":[%s]}",
                               server_sid, name, INPUT_PORT, PROTO_VERSION, DAEMON_VERSION, players);
            sendto(disc_sock, reply, len, 0, (struct sockaddr *)&from, alen);
        }
        alen = sizeof(from);
    }
}

/* ------------------------------------------------------------------ housekeeping */

static void on_timer(void) {
    uint64_t exp;
    if (read(timer_fd, &exp, sizeof(exp)) < 0) {}
    int64_t t = now_ms();
    for (int i = 0; i < MAX_CLIENTS; i++) {
        client_t *c = &clients[i];
        if (!c->used) continue;
        int64_t idle = t - c->last_seen;
        if (idle > RELEASE_AFTER_MS && !c->released) {
            logf_("P%d (%s) silent: releasing inputs", c->slot, c->name);
            release_all(i);
        }
        if (idle > DESTROY_AFTER_MS) {
            logf_("P%d (%s) gone: removing devices", c->slot, c->name);
            for (int k = 1; k < KIND_COUNT; k++) dev_destroy(c, k);
            c->used = 0;
        }
    }
}

static void read_device_name(void) {
    FILE *p = popen("settings get global device_name 2>/dev/null", "r");
    if (p) {
        char line[128];
        if (fgets(line, sizeof(line), p)) {
            line[strcspn(line, "\r\n")] = 0;
            if (line[0] && strcmp(line, "null")) snprintf(device_name, sizeof(device_name), "%s", line);
        }
        pclose(p);
    }
    /* Server id = FNV-1a 48-bit hash of the device name (the TV app computes the same). */
    uint64_t h = 1469598103934665603ULL;
    for (const char *s = device_name; *s; s++) { h ^= (uint8_t)*s; h *= 1099511628211ULL; }
    snprintf(server_sid, sizeof(server_sid), "%012llx", (unsigned long long)(h & 0xFFFFFFFFFFFFULL));
}

static int udp_bind(int port) {
    int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC | SOCK_NONBLOCK, 0);
    int one = 1;
    setsockopt(s, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));
    setsockopt(s, SOL_SOCKET, SO_BROADCAST, &one, sizeof(one));
    int tos = 0xB8; /* DSCP EF: hint Wi-Fi WMM voice queue for low latency */
    setsockopt(s, IPPROTO_IP, IP_TOS, &tos, sizeof(tos));
    struct sockaddr_in a = { .sin_family = AF_INET, .sin_port = htons(port), .sin_addr.s_addr = htonl(INADDR_ANY) };
    if (bind(s, (struct sockaddr *)&a, sizeof(a)) < 0) { close(s); return -1; }
    return s;
}

int main(int argc, char **argv) {
    (void)argc; (void)argv;
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, SIG_IGN);
    mkdir(STATE_DIR, 0700);
    srand((unsigned)time(NULL) ^ (unsigned)getpid());

    in_sock = udp_bind(INPUT_PORT);
    if (in_sock < 0) { logf_("port %d busy: fireimed already running?", INPUT_PORT); return 1; }
    disc_sock = udp_bind(DISCOVERY_PORT);
    if (disc_sock < 0) { logf_("discovery port %d busy", DISCOVERY_PORT); return 1; }
    read_device_name();

    ep = epoll_create1(EPOLL_CLOEXEC);
    struct epoll_event e = { .events = EPOLLIN };
    e.data.u32 = 1; epoll_ctl(ep, EPOLL_CTL_ADD, in_sock, &e);
    e.data.u32 = 2; epoll_ctl(ep, EPOLL_CTL_ADD, disc_sock, &e);
    timer_fd = timerfd_create(CLOCK_MONOTONIC, TFD_CLOEXEC | TFD_NONBLOCK);
    struct itimerspec it = { .it_interval = { 1, 0 }, .it_value = { 1, 0 } };
    timerfd_settime(timer_fd, 0, &it, NULL);
    e.data.u32 = 3; epoll_ctl(ep, EPOLL_CTL_ADD, timer_fd, &e);

    logf_("fireimed v%d ready: '%s' sid %s, udp %d/%d", DAEMON_VERSION, device_name, server_sid, DISCOVERY_PORT, INPUT_PORT);

    struct epoll_event evs[32];
    for (;;) {
        int n = epoll_wait(ep, evs, 32, -1);
        if (n < 0) { if (errno == EINTR) continue; break; }
        for (int i = 0; i < n; i++) {
            uint32_t k = evs[i].data.u32;
            if (k == 1) on_input_packet();
            else if (k == 2) on_discovery();
            else if (k == 3) on_timer();
            else if (k & 0x10000) on_uhid_event((k >> 8) & 0xFF, k & 0xFF);
        }
    }
    return 0;
}
