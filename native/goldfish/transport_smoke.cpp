#include <arpa/inet.h>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <netinet/in.h>
#include <sys/socket.h>
#include <thread>
#include <unistd.h>

namespace {
bool send_all(int fd, const void *data, size_t length) {
    const auto *bytes = static_cast<const unsigned char *>(data);
    size_t sent = 0;
    while (sent < length) {
        ssize_t n = ::send(fd, bytes + sent, length - sent, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        sent += static_cast<size_t>(n);
    }
    return true;
}

bool recv_all(int fd, void *data, size_t length) {
    auto *bytes = static_cast<unsigned char *>(data);
    size_t received = 0;
    while (received < length) {
        ssize_t n = ::recv(fd, bytes + received, length - received, 0);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        received += static_cast<size_t>(n);
    }
    return true;
}
}

int main() {
    static_assert(sizeof(uint32_t) == 4, "Goldfish handshake must be four bytes");

    int listener = ::socket(AF_INET, SOCK_STREAM, 0);
    if (listener < 0) return 1;

    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = 0;
    if (::bind(listener, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0
            || ::listen(listener, 1) != 0) {
        ::close(listener);
        return 2;
    }

    socklen_t address_length = sizeof(address);
    if (::getsockname(listener, reinterpret_cast<sockaddr *>(&address), &address_length) != 0
            || address.sin_addr.s_addr != htonl(INADDR_LOOPBACK)) {
        ::close(listener);
        return 3;
    }

    bool server_ok = false;
    std::thread server([&]() {
        int peer = ::accept(listener, nullptr, nullptr);
        if (peer < 0) return;
        uint32_t flags = UINT32_MAX;
        const uint32_t ack = 0x47444631; // "GDF1": test acknowledgement, not a GLES opcode.
        server_ok = recv_all(peer, &flags, sizeof(flags)) && flags == 0
                && send_all(peer, &ack, sizeof(ack));
        ::close(peer);
    });

    int client = ::socket(AF_INET, SOCK_STREAM, 0);
    if (client < 0) {
        server.join();
        ::close(listener);
        return 4;
    }
    if (::connect(client, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0) {
        ::close(client);
        server.join();
        ::close(listener);
        return 5;
    }

    const uint32_t client_flags = 0;
    uint32_t ack = 0;
    bool client_ok = send_all(client, &client_flags, sizeof(client_flags))
            && recv_all(client, &ack, sizeof(ack)) && ack == 0x47444631;
    ::close(client);
    server.join();
    ::close(listener);

    if (!server_ok || !client_ok) {
        std::fprintf(stderr, "Goldfish four-byte clientFlags handshake failed\n");
        return 6;
    }
    std::puts("Goldfish loopback transport smoke: four-byte zero clientFlags handshake passed");
    return 0;
}
