#include "TcpStream.h"

#include <cstdint>
#include <cstdio>
#include <cstring>

namespace {
constexpr unsigned short kPort = 22468;
constexpr uint32_t kExpectedAck = 0x47444631; // GDF1, a test-only acknowledgement.
}

int main() {
    static_assert(sizeof(unsigned int) == 4, "Goldfish clientFlags must be four bytes");

    TcpStream listener;
    if (listener.listen(kPort, true) < 0) {
        std::fprintf(stderr, "AOSP TcpStream could not bind 127.0.0.1:%u\n", kPort);
        return 1;
    }

    TcpStream publicBind;
    if (publicBind.listen(static_cast<unsigned short>(kPort + 1), false) == 0) {
        std::fprintf(stderr, "TcpStream unexpectedly accepted a non-loopback bind request\n");
        return 2;
    }

    TcpStream remoteClient;
    if (remoteClient.connect("192.0.2.1", kPort) == 0) {
        std::fprintf(stderr, "TcpStream unexpectedly accepted a non-loopback destination\n");
        return 3;
    }

    TcpStream client;
    if (client.connect("127.0.0.1", kPort) < 0) {
        std::fprintf(stderr, "AOSP TcpStream could not connect to the loopback listener\n");
        return 4;
    }

    // Accept after connect: the kernel queues the local connection, avoiding a
    // test-only thread and exercising the actual AOSP TcpStream implementation.
    TcpStream *peer = listener.accept();
    if (!peer) {
        std::fprintf(stderr, "AOSP TcpStream could not accept the loopback client\n");
        return 5;
    }

    unsigned int *flags = static_cast<unsigned int *>(client.allocBuffer(sizeof(unsigned int)));
    if (!flags) {
        delete peer;
        std::fprintf(stderr, "Client could not allocate the four-byte flags preamble\n");
        return 6;
    }
    *flags = 0;
    if (client.commitBuffer(sizeof(unsigned int)) < 0) {
        delete peer;
        std::fprintf(stderr, "Client could not send the four-byte flags preamble\n");
        return 7;
    }

    unsigned int receivedFlags = 0xffffffffU;
    if (!peer->readFully(&receivedFlags, sizeof(receivedFlags)) || receivedFlags != 0) {
        delete peer;
        std::fprintf(stderr, "Server did not receive the expected zero clientFlags field\n");
        return 8;
    }

    uint32_t *reply = static_cast<uint32_t *>(peer->allocBuffer(sizeof(uint32_t)));
    if (!reply) {
        delete peer;
        std::fprintf(stderr, "Server could not allocate its smoke-test acknowledgement\n");
        return 9;
    }
    *reply = kExpectedAck;
    if (peer->commitBuffer(sizeof(uint32_t)) < 0) {
        delete peer;
        std::fprintf(stderr, "Server could not send the smoke-test acknowledgement\n");
        return 10;
    }

    uint32_t acknowledgement = 0;
    const bool clientReceived = client.readFully(&acknowledgement, sizeof(acknowledgement))
            && acknowledgement == kExpectedAck;
    delete peer;
    if (!clientReceived) {
        std::fprintf(stderr, "Client did not receive the expected test acknowledgement\n");
        return 11;
    }

    std::puts("AOSP TcpStream loopback smoke: four-byte zero clientFlags exchange passed");
    std::puts("Non-loopback listener and client requests were rejected");
    return 0;
}
