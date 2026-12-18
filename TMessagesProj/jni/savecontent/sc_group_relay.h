// SaveContent: our TURN relay for group voice/video chats.
//
// Where Telegram is blocked (Iraq) a group call's ICE to Telegram's group-call
// server (e.g. 91.108.17.x:32000) never connects. The app hands this our coturn
// credential before each group call (NativeInstance.scSetGroupRelay, decided in
// SaveContentCallRelay.applyGroup: only where the probe finds Telegram's call
// servers blocked), and the two group engines add it to their ICE servers, so
// the call can go through our relay. Empty host = no relay.
#pragma once

#include <string>

namespace savecontent {

struct GroupRelay {
    std::string host;
    int port = 0;
    std::string username;
    std::string password;
};

void setGroupRelay(const std::string &host, int port, const std::string &username, const std::string &password);
// false when no relay is set
bool groupRelay(GroupRelay &out);

}  // namespace savecontent
