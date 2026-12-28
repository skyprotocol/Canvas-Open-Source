
#include <android/log.h>
#include "ThirdParty/enet.h"
#include <jni.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

namespace LocalEnetServer {
namespace {

constexpr const char* kTag = "LocalEnetServer";

// Verified retail message types from Sky Private Project captures.
constexpr uint8_t kMsgJoinGame = 3;
constexpr uint8_t kMsgLevelUpdate = 4;
constexpr uint8_t kMsgPlayerLeft = 7;
constexpr uint8_t kMsgNetTimePing = 12;
constexpr uint8_t kMsgNetTimePong = 13;
constexpr uint8_t kMsgGame = 14;
constexpr uint8_t kMsgPlayerSync = 17;

constexpr uint8_t kGameSubtypeStateDelta = 0x03;
constexpr uint8_t kGameSubtypeLocalMetadata = 0x07;
constexpr uint8_t kGameSubtypeClientControl = 0x0C;
constexpr uint8_t kGameSubtypeSnapshotAck = 0x0E;
constexpr uint8_t kGameSubtypeSessionControl = 0x11;

struct PeerState {
    bool joined = false;
    uint8_t playerId = 0;
    uint8_t levelSequence = 0;
    std::array<uint8_t, 16> accountId{};
    std::array<uint8_t, 4> routingToken{};
};

std::mutex g_lifecycleMutex;
std::atomic<bool> g_running{false};
std::atomic<uint16_t> g_boundPort{0};
ENetHost* g_host = nullptr;
std::thread g_thread;
std::unordered_map<ENetPeer*, PeerState> g_peers;

void sendPacket(ENetPeer* peer, uint8_t channelId,
                const std::vector<uint8_t>& data, enet_uint32 flags) {
    if (!peer || data.empty()) return;
    ENetPacket* packet = enet_packet_create(data.data(), data.size(), flags);
    if (packet && enet_peer_send(peer, channelId, packet) < 0) {
        enet_packet_destroy(packet);
    }
}

uint8_t allocatePlayerId() {
    for (unsigned int candidate = 1; candidate < 255; ++candidate) {
        bool used = false;
        for (const auto& entry : g_peers) {
            if (entry.second.joined && entry.second.playerId == candidate) {
                used = true;
                break;
            }
        }
        if (!used) return static_cast<uint8_t>(candidate);
    }
    return 0;
}

void sendRosterAndSessionControl(ENetPeer* peer, const PeerState& state) {
    const uint16_t payloadLength = static_cast<uint16_t>(1 + 37);
    std::vector<uint8_t> roster(3 + payloadLength, 0);
    roster[0] = kMsgPlayerSync;
    std::memcpy(roster.data() + 1, &payloadLength, sizeof(payloadLength));
    roster[3] = 1; // Single local player record.

    size_t offset = 4;
    roster[offset++] = state.playerId;
    std::memcpy(roster.data() + offset, state.accountId.data(), state.accountId.size());
    offset += state.accountId.size();
    offset += 16; // Optional platform UUID (zeros for local sandbox).
    std::memcpy(roster.data() + offset, state.routingToken.data(), state.routingToken.size());

    sendPacket(peer, 0, roster, ENET_PACKET_FLAG_RELIABLE);

    // Routing-session control immediately follows PlayerSync in retail captures.
    std::vector<uint8_t> sessionControl{
        kMsgGame, 9, 0,
        kGameSubtypeSessionControl, 0, 0,
        state.routingToken[0], state.routingToken[1],
        state.routingToken[2], state.routingToken[3],
        1, 0
    };
    sendPacket(peer, 0, sessionControl, ENET_PACKET_FLAG_RELIABLE);
}

void handleRetailPacket(ENetPeer* peer, const uint8_t* data, size_t size) {
    // Retail client-to-server packets carry a 4-byte connection prefix.
    if (!peer || !data || size < 5) return;
    const uint8_t messageType = data[4];

    if (messageType == kMsgJoinGame) {
        if (size < 22) return;
        PeerState& state = g_peers[peer];
        if (!state.joined) {
            state.playerId = allocatePlayerId();
            if (state.playerId == 0) return;
        }
        std::copy_n(data + 6, state.accountId.size(), state.accountId.begin());
        std::copy_n(data + size - state.routingToken.size(),
                    state.routingToken.size(), state.routingToken.begin());
        state.joined = true;
        __android_log_print(ANDROID_LOG_INFO, kTag,
                            "Local JoinGame: player=%u (%zu bytes)",
                            state.playerId, size);
        sendRosterAndSessionControl(peer, state);
        return;
    }

    auto found = g_peers.find(peer);
    if (found == g_peers.end() || !found->second.joined) return;
    PeerState& state = found->second;

    if (messageType == kMsgNetTimePing) {
        std::vector<uint8_t> pong(21, 0);
        pong[0] = kMsgNetTimePong;
        const uint32_t payloadLength = 18;
        std::memcpy(pong.data() + 1, &payloadLength, sizeof(payloadLength));
        const double nowSeconds = std::chrono::duration<double>(
            std::chrono::system_clock::now().time_since_epoch()).count();
        std::memcpy(pong.data() + 5, &nowSeconds, sizeof(nowSeconds));
        sendPacket(peer, 1, pong, 0);
        return;
    }

    if (messageType == kMsgLevelUpdate) {
        if (size < 24) return;
        std::array<uint8_t, 4> updatedLevel{};
        std::copy_n(data + 20, updatedLevel.size(), updatedLevel.begin());
        const bool levelChanged = updatedLevel != state.routingToken;
        state.routingToken = updatedLevel;
        state.levelSequence = data[5];
        if (levelChanged) {
            sendRosterAndSessionControl(peer, state);
        }
        return;
    }

    if (messageType == kMsgGame) {
        if (size < 9) return;
        const uint8_t subtype = data[6];
        state.levelSequence = data[7];

        if (subtype == kGameSubtypeSessionControl ||
            subtype == kGameSubtypeLocalMetadata ||
            subtype == kGameSubtypeClientControl ||
            subtype == kGameSubtypeSnapshotAck) {
            return;
        }

        if (subtype == kGameSubtypeStateDelta && size >= 12) {
            const uint8_t savedSequence = data[9];
            if (savedSequence != 0) {
                std::vector<uint8_t> ack{
                    kMsgGame, 5, 0,
                    kGameSubtypeSnapshotAck, state.levelSequence, 0,
                    savedSequence, 1
                };
                sendPacket(peer, 0, ack, 0);
            }
        }
        return;
    }

    if (messageType == kMsgPlayerLeft) {
        g_peers.erase(peer);
    }
}

void networkLoop() {
    ENetEvent event;
    while (g_running.load()) {
        int result = enet_host_service(g_host, &event, 10);
        if (result <= 0) continue;

        switch (event.type) {
            case ENET_EVENT_TYPE_CONNECT:
                __android_log_print(ANDROID_LOG_INFO, kTag,
                                    "Local ENet peer connected (port %u)",
                                    event.peer->address.port);
                break;
            case ENET_EVENT_TYPE_RECEIVE:
                if (event.packet && event.packet->data && event.packet->dataLength > 0) {
                    handleRetailPacket(event.peer, event.packet->data, event.packet->dataLength);
                }
                if (event.packet) {
                    enet_packet_destroy(event.packet);
                }
                break;
            case ENET_EVENT_TYPE_DISCONNECT:
                __android_log_print(ANDROID_LOG_INFO, kTag, "Local ENet peer disconnected");
                g_peers.erase(event.peer);
                break;
            case ENET_EVENT_TYPE_NONE:
            default:
                break;
        }
    }
}

} // namespace

bool start(const char* hostIp, uint16_t port) {
    std::lock_guard<std::mutex> lock(g_lifecycleMutex);
    if (g_running.load()) return true;

    if (enet_initialize() != 0) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "enet_initialize failed");
        return false;
    }

    ENetAddress address{};
    const char* bindIp = (hostIp && hostIp[0] != '\0') ? hostIp : "127.0.0.1";
    if (enet_address_set_host_ip(&address, bindIp) != 0) {
        address.host = ENET_HOST_ANY;
    }
    address.port = port;

    g_host = enet_host_create(&address, 8, 4, 0, 0);
    if (!g_host && port != 0) {
        // Fallback to any free UDP port if the default port is busy.
        address.port = 0;
        g_host = enet_host_create(&address, 8, 4, 0, 0);
    }
    if (!g_host) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "enet_host_create failed on %s:%u", bindIp, port);
        enet_deinitialize();
        return false;
    }

    g_host->checksum = enet_crc32;
    g_boundPort.store(g_host->address.port);
    g_peers.clear();
    g_running.store(true);
    g_thread = std::thread(networkLoop);
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "Local ENet server listening on %s:%u",
                        bindIp, g_boundPort.load());
    return true;
}

void stop() {
    std::lock_guard<std::mutex> lock(g_lifecycleMutex);
    if (!g_running.load()) return;

    g_running.store(false);
    if (g_thread.joinable()) {
        g_thread.join();
    }
    g_peers.clear();
    if (g_host) {
        enet_host_destroy(g_host);
        g_host = nullptr;
    }
    g_boundPort.store(0);
    enet_deinitialize();
    __android_log_print(ANDROID_LOG_INFO, kTag, "Local ENet server stopped");
}

bool isRunning() {
    return g_running.load();
}

uint16_t getPort() {
    return g_boundPort.load();
}

} // namespace LocalEnetServer

extern "C" JNIEXPORT jboolean JNICALL
Java_git_artdeell_skymodloader_server_LocalEnetBridge_nativeStart(
        JNIEnv* env, jclass clazz, jstring host, jint port) {
    (void)clazz;
    std::string hostStr = "127.0.0.1";
    if (host) {
        const char* chars = env->GetStringUTFChars(host, nullptr);
        if (chars) {
            hostStr = chars;
            env->ReleaseStringUTFChars(host, chars);
        }
    }
    if (port < 0 || port > 65535) port = 5413;
    return LocalEnetServer::start(hostStr.c_str(), static_cast<uint16_t>(port)) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_git_artdeell_skymodloader_server_LocalEnetBridge_nativeStop(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    LocalEnetServer::stop();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_git_artdeell_skymodloader_server_LocalEnetBridge_nativeIsRunning(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return LocalEnetServer::isRunning() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_git_artdeell_skymodloader_server_LocalEnetBridge_nativeGetPort(JNIEnv* env, jclass clazz) {
    (void)env;
    (void)clazz;
    return static_cast<jint>(LocalEnetServer::getPort());
}
