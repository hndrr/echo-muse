// UML の BESS (Ethernet over SOCK_SEQPACKET) と libslirp を接続する。
// 単一ゲストの ADB 専用。ゲストから外部とホストへの接続は許可しない。
#include <errno.h>
#include <poll.h>
#include <slirp/libslirp.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

static int guest;
static struct pollfd *fds;
static size_t count, capacity;

static int64_t clock_ns(void *opaque)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

static ssize_t send_packet(const void *buf, size_t size, void *opaque)
{
    return send(guest, buf, size, MSG_NOSIGNAL | MSG_DONTWAIT);
}

static int add_fd(int fd, int events, void *opaque)
{
    if (count == capacity) {
        capacity = capacity ? capacity * 2 : 16;
        fds = reallocarray(fds, capacity, sizeof(*fds));
        if (!fds) {
            perror("reallocarray");
            exit(1);
        }
    }
    short mask = 0;
    if (events & SLIRP_POLL_IN)  mask |= POLLIN;
    if (events & SLIRP_POLL_OUT) mask |= POLLOUT;
    if (events & SLIRP_POLL_PRI) mask |= POLLPRI;
    fds[count] = (struct pollfd){ .fd = fd, .events = mask };
    return count++;
}

static int revents(int index, void *opaque)
{
    short mask = fds[index].revents;
    int events = 0;
    if (mask & POLLIN)  events |= SLIRP_POLL_IN;
    if (mask & POLLOUT) events |= SLIRP_POLL_OUT;
    if (mask & POLLPRI) events |= SLIRP_POLL_PRI;
    if (mask & (POLLERR | POLLNVAL)) events |= SLIRP_POLL_ERR;
    if (mask & POLLHUP) events |= SLIRP_POLL_HUP;
    return events;
}

// 毎回 poll 対象を作り直す。IPv4 のみで、別スレッドや IPv6 のタイマーは使わない。
static void fd_changed(int fd, void *opaque) {}
static void notify(void *opaque) {}
static void guest_error(const char *msg, void *opaque) { fprintf(stderr, "%s\n", msg); }

static int forward(Slirp *net)
{
    for (;;) {
        uint32_t ms = 50;
        count = 0;
        add_fd(guest, SLIRP_POLL_IN, NULL);
        slirp_pollfds_fill(net, &ms, add_fd, NULL);
        if (poll(fds, count, ms) < 0) {
            if (errno == EINTR) continue;
            perror("poll");
            return 1;
        }
        slirp_pollfds_poll(net, 0, revents, NULL);
        if (fds[0].revents) {
            unsigned char packet[65536];
            ssize_t len = recv(guest, packet, sizeof(packet), 0);
            if (len == 0) return 0;
            if (len < 0) {
                if (errno == EINTR) continue;
                perror("recv");
                return 1;
            }
            slirp_input(net, packet, len);
        }
    }
}

static struct in_addr ip(const char *addr)
{
    return (struct in_addr){ .s_addr = inet_addr(addr) };
}

int main(void)
{
    SlirpCb cb = {
        .send_packet = send_packet, .clock_get_ns = clock_ns,
        .register_poll_fd = fd_changed, .unregister_poll_fd = fd_changed,
        .notify = notify, .guest_error = guest_error,
    };
    SlirpConfig config = {
        .version = 3, .restricted = 1, .disable_host_loopback = true,
        .in_enabled = true, .vnetwork = ip("192.168.100.0"),
        .vnetmask = ip("255.255.255.0"), .vhost = ip("192.168.100.1"),
        .vdhcp_start = ip("192.168.100.50"), .vnameserver = ip("192.168.100.2"),
    };
    Slirp *net = slirp_new(&config, &cb, NULL);
    if (!net || slirp_add_hostfwd(net, 0, ip("127.0.0.1"), 15555,
                                  ip("192.168.100.50"), 5555) != 0) {
        fprintf(stderr, "Cannot forward 127.0.0.1:15555 to Android ADB\n");
        return 1;
    }

    struct sockaddr_un addr = { .sun_family = AF_UNIX, .sun_path = "net.sock" };
    int server = socket(AF_UNIX, SOCK_SEQPACKET, 0);
    if (server < 0 || bind(server, (struct sockaddr *)&addr, sizeof(addr)) ||
        listen(server, 1)) {
        perror("net.sock");
        return 1;
    }
    guest = accept(server, NULL, NULL);
    close(server);
    unlink(addr.sun_path);
    if (guest < 0) {
        perror("accept");
        return 1;
    }
    int result = forward(net);
    slirp_cleanup(net);
    close(guest);
    free(fds);
    return result;
}
