#include "savecontent/sc_group_relay.h"

#include <mutex>

namespace savecontent {

namespace {
std::mutex gMutex;
GroupRelay gRelay;
}  // namespace

void setGroupRelay(const std::string &host, int port, const std::string &username, const std::string &password) {
    std::lock_guard<std::mutex> lock(gMutex);
    gRelay.host = host;
    gRelay.port = port;
    gRelay.username = username;
    gRelay.password = password;
}

bool groupRelay(GroupRelay &out) {
    std::lock_guard<std::mutex> lock(gMutex);
    if (gRelay.host.empty() || gRelay.port <= 0 || gRelay.username.empty() || gRelay.password.empty()) {
        return false;
    }
    out = gRelay;
    return true;
}

}  // namespace savecontent
