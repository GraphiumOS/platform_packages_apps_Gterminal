// termd: GraphiumOS terminal daemon.
//
// Runs as the `shell` uid (see termd.rc) and is started by init only while
// persist.graphium.termd.enabled=1. Listens on /dev/socket/termd. For every
// accepted connection a handler process checks the peer, allocates a PTY,
// runs /system/bin/sh on it (it transitions to the `shell` SELinux domain)
// and relays bytes between the socket and the PTY.
//
// Wire format, both directions: [type:1][len:2 big endian][payload:len]
//   client -> daemon: 'O' open   payload: rows:u16 cols:u16 term\0 [command]
//                     'D' data   payload: bytes for the pty
//                     'R' resize payload: rows:u16 cols:u16
//   daemon -> client: 'D' data   payload: bytes from the pty
//                     'X' exit   payload: status:i32 (big endian)
//                     'E' error  payload: message
#define LOG_TAG "termd"

#include <android-base/logging.h>
#include <android-base/properties.h>
#include <android-base/unique_fd.h>
#include <cutils/sockets.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <selinux/selinux.h>
#include <signal.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/wait.h>
#include <unistd.h>

#include <string>
#include <vector>

using android::base::unique_fd;

namespace {

constexpr const char* kSocketName = "termd";
constexpr const char* kEnableProp = "persist.graphium.termd.enabled";
constexpr size_t kMaxFrame = 8192;
constexpr int kMaxSessions = 8;
constexpr uid_t kFirstAppUid = 10000;

volatile sig_atomic_t g_sessions = 0;

void OnSigChld(int) {
    int saved = errno;
    while (waitpid(-1, nullptr, WNOHANG) > 0) {
        if (g_sessions > 0) g_sessions--;
    }
    errno = saved;
}

bool WriteAll(int fd, const void* buf, size_t len) {
    const char* p = static_cast<const char*>(buf);
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            if (errno == EAGAIN) {
                pollfd pfd{fd, POLLOUT, 0};
                poll(&pfd, 1, 1000);
                continue;
            }
            return false;
        }
        p += n;
        len -= n;
    }
    return true;
}

bool SendFrame(int fd, char type, const void* payload, size_t len) {
    if (len > kMaxFrame) return false;
    uint8_t hdr[3] = {static_cast<uint8_t>(type), static_cast<uint8_t>(len >> 8),
                      static_cast<uint8_t>(len & 0xff)};
    return WriteAll(fd, hdr, 3) && (len == 0 || WriteAll(fd, payload, len));
}

void SendError(int fd, const std::string& msg) { SendFrame(fd, 'E', msg.data(), msg.size()); }

// Only platform-signed apps (SELinux domain platform_app) running as an app uid
// may open a session. SELinux already limits who can connect to the socket;
// this is a second check.
bool PeerAllowed(int fd) {
    ucred cred{};
    socklen_t len = sizeof(cred);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &cred, &len) != 0) return false;
    if (cred.uid < kFirstAppUid) return false;
    char* con = nullptr;
    if (getpeercon(fd, &con) != 0) return false;
    // platform_app, or a versioned variant such as platform_app_36.
    bool ok = strncmp(con, "u:r:platform_app", strlen("u:r:platform_app")) == 0;
    freecon(con);
    return ok;
}

// Reads exactly one frame. Returns false on EOF/error.
bool ReadFrame(int fd, char* type, std::vector<uint8_t>* payload) {
    uint8_t hdr[3];
    size_t got = 0;
    while (got < 3) {
        ssize_t n = read(fd, hdr + got, 3 - got);
        if (n == 0) return false;
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        got += n;
    }
    size_t len = (hdr[1] << 8) | hdr[2];
    if (len > kMaxFrame) return false;
    payload->resize(len);
    got = 0;
    while (got < len) {
        ssize_t n = read(fd, payload->data() + got, len - got);
        if (n == 0) return false;
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        got += n;
    }
    *type = static_cast<char>(hdr[0]);
    return true;
}

void SetWinSize(int ptyfd, uint16_t rows, uint16_t cols) {
    winsize ws{};
    ws.ws_row = rows ? rows : 24;
    ws.ws_col = cols ? cols : 80;
    ioctl(ptyfd, TIOCSWINSZ, &ws);
}

[[noreturn]] void ExecShell(const std::string& term, const std::string& command) {
    for (int fd = 3; fd < 1024; fd++) close(fd);
    signal(SIGCHLD, SIG_DFL);
    setenv("TERM", term.empty() ? "xterm-256color" : term.c_str(), 1);
    setenv("HOME", "/data/local/tmp", 1);
    setenv("TMPDIR", "/data/local/tmp", 1);  // mksh heredocs need a writable temp dir
    setenv("SHELL", "/system/bin/sh", 1);
    setenv("PATH", "/product/bin:/apex/com.android.runtime/bin:/apex/com.android.art/bin:"
                   "/system_ext/bin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin", 1);
    // termd itself may not search /data/local/tmp (neverallow); start in / and let
    // the user cd. The shell runs in the shell domain and can use $HOME.
    if (chdir("/") != 0) _exit(127);
    if (command.empty()) {
        execl("/system/bin/sh", "-sh", nullptr);
    } else {
        execl("/system/bin/sh", "sh", "-c", command.c_str(), nullptr);
    }
    _exit(127);
}

void HandleSession(int sock) {
    if (!PeerAllowed(sock)) {
        LOG(WARNING) << "rejected peer";
        SendError(sock, "peer not allowed");
        return;
    }
    char type;
    std::vector<uint8_t> p;
    if (!ReadFrame(sock, &type, &p) || type != 'O' || p.size() < 5) {
        SendError(sock, "bad open");
        return;
    }
    uint16_t rows = (p[0] << 8) | p[1];
    uint16_t cols = (p[2] << 8) | p[3];
    std::string rest(p.begin() + 4, p.end());
    size_t nul = rest.find('\0');
    std::string term = rest.substr(0, nul);
    std::string command = nul == std::string::npos ? "" : rest.substr(nul + 1);

    winsize ws{};
    ws.ws_row = rows ? rows : 24;
    ws.ws_col = cols ? cols : 80;
    int master = -1;
    pid_t pid = forkpty(&master, nullptr, nullptr, &ws);
    if (pid < 0) {
        SendError(sock, "forkpty failed");
        return;
    }
    if (pid == 0) ExecShell(term, command);
    unique_fd master_fd(master);
    LOG(INFO) << "session started pid=" << pid;

    int status = 0;
    bool child_done = false;
    bool sock_open = true;
    uint8_t buf[4096];
    while (true) {
        pollfd fds[2] = {{sock, POLLIN, 0}, {master, POLLIN, 0}};
        int r = poll(fds, 2, 500);
        if (r < 0 && errno != EINTR) break;
        if (r > 0 && (fds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
            char t;
            if (!ReadFrame(sock, &t, &p)) {
                sock_open = false;
                break;
            }
            if (t == 'D') {
                if (!WriteAll(master, p.data(), p.size())) break;
            } else if (t == 'R' && p.size() >= 4) {
                SetWinSize(master, (p[0] << 8) | p[1], (p[2] << 8) | p[3]);
            }
        }
        if (r > 0 && (fds[1].revents & (POLLIN | POLLHUP))) {
            ssize_t n = read(master, buf, sizeof(buf));
            if (n > 0) {
                if (!SendFrame(sock, 'D', buf, n)) {
                    sock_open = false;
                    break;
                }
            } else if (n == 0 || (n < 0 && errno == EIO)) {
                break;  // child closed the pty
            }
        }
        if (waitpid(pid, &status, WNOHANG) == pid) {
            child_done = true;
            // drain what's left
            ssize_t n;
            while ((n = read(master, buf, sizeof(buf))) > 0) SendFrame(sock, 'D', buf, n);
            break;
        }
    }
    if (!child_done) {
        kill(-pid, SIGHUP);
        kill(pid, SIGKILL);
        waitpid(pid, &status, 0);
    }
    if (sock_open) {
        int code = WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status);
        uint8_t out[4] = {static_cast<uint8_t>(code >> 24), static_cast<uint8_t>(code >> 16),
                          static_cast<uint8_t>(code >> 8), static_cast<uint8_t>(code)};
        SendFrame(sock, 'X', out, 4);
    }
    LOG(INFO) << "session ended pid=" << pid;
}

}  // namespace

int main() {
    android::base::InitLogging(nullptr, android::base::LogdLogger(android::base::SYSTEM));
    signal(SIGPIPE, SIG_IGN);
    struct sigaction sa{};
    sa.sa_handler = OnSigChld;
    sa.sa_flags = SA_RESTART | SA_NOCLDSTOP;
    sigaction(SIGCHLD, &sa, nullptr);

    int server = android_get_control_socket(kSocketName);
    if (server < 0) {
        LOG(FATAL) << "no control socket " << kSocketName;
    }
    if (listen(server, 4) != 0) PLOG(FATAL) << "listen";
    LOG(INFO) << "listening";

    while (true) {
        int client = accept4(server, nullptr, nullptr, SOCK_CLOEXEC);
        if (client < 0) {
            if (errno == EINTR) continue;
            PLOG(ERROR) << "accept";
            sleep(1);
            continue;
        }
        unique_fd client_fd(client);
        if (!android::base::GetBoolProperty(kEnableProp, false)) {
            SendError(client, "terminal daemon disabled");
            continue;
        }
        if (g_sessions >= kMaxSessions) {
            SendError(client, "too many sessions");
            continue;
        }
        g_sessions++;
        pid_t pid = fork();
        if (pid == 0) {
            close(server);
            sa.sa_handler = SIG_DFL;
            sigaction(SIGCHLD, &sa, nullptr);
            HandleSession(client);
            _exit(0);
        }
        if (pid < 0) g_sessions--;
    }
}
