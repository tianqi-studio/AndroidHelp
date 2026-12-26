/*
 * AndroidHelp PTY helper（NDK C 可执行程序）
 *
 * 作用：以提权身份（root 或 Shizuku 的 shell）在伪终端中启动一个交互式 shell，
 *      并通过 stdin/stdout 上的二进制成帧协议与 App 进程通信。
 *
 * 启动方式：
 *   libpty_helper.so <shell-path> <cols> <rows>
 *
 * 成帧协议（全部使用大端序）：
 *   父进程(App) -> helper (helper 的 stdin)：
 *     [1][len:u32][bytes...]            INPUT   把 bytes 写入 PTY 主端
 *     [2][cols:u16][rows:u16]           RESIZE  修改 PTY 窗口大小（触发 SIGWINCH）
 *     [3]                               CLOSE   结束会话（向子进程组发 SIGHUP）
 *     stdin 关闭(EOF) 等价于 CLOSE
 *   helper -> 父进程(helper 的 stdout)：
 *     [1][len:u32][bytes...]            OUTPUT  PTY 输出的原始字节
 *     [2][exitCode:u32][signal:u32]     EXIT    子进程退出（最多发送一次）
 *   helper 的诊断信息写到 stderr（App 会把它们记入日志）。
 *
 * 说明：
 *   - 使用 openpty(3)（bionic，API 23+），在子进程中 setsid() 并 TIOCSCTTY 获取控制终端，
 *     因此 job control、Ctrl+C、vim/top 等全屏程序均按真实终端工作。
 *   - 父进程用 poll 同时监听 stdin（控制帧）与 PTY 主端（输出），不会忙等。
 */

#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pty.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <time.h>
#include <unistd.h>

#define FRAME_OUTPUT 1
#define FRAME_EXIT 2

#define CTRL_INPUT 1
#define CTRL_RESIZE 2
#define CTRL_CLOSE 3

/* 单帧控制数据的上限（64KB），超过视为协议错误并关闭会话 */
#define MAX_CTRL_FRAME (64 * 1024)

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *) buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        p += n;
        len -= (size_t) n;
    }
    return 0;
}

static void put_u32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t) (v >> 24);
    p[1] = (uint8_t) (v >> 16);
    p[2] = (uint8_t) (v >> 8);
    p[3] = (uint8_t) v;
}

static uint32_t get_u32(const uint8_t *p) {
    return ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) | ((uint32_t) p[2] << 8) |
           (uint32_t) p[3];
}

static int send_output_frame(const void *data, size_t len) {
    uint8_t hdr[5];
    hdr[0] = FRAME_OUTPUT;
    put_u32(hdr + 1, (uint32_t) len);
    if (write_all(STDOUT_FILENO, hdr, sizeof(hdr)) != 0) return -1;
    return write_all(STDOUT_FILENO, data, len);
}

static void send_exit_frame(int exit_code, int signal_num) {
    uint8_t frame[9];
    frame[0] = FRAME_EXIT;
    put_u32(frame + 1, (uint32_t) exit_code);
    put_u32(frame + 5, (uint32_t) signal_num);
    (void) write_all(STDOUT_FILENO, frame, sizeof(frame));
}

static void sleep_ms(long ms) {
    struct timespec ts;
    ts.tv_sec = ms / 1000;
    ts.tv_nsec = (ms % 1000) * 1000000L;
    nanosleep(&ts, NULL);
}

int main(int argc, char **argv) {
    if (argc < 2) {
        fprintf(stderr, "androidhelp-pty: usage: %s <shell-path> [cols rows]\n", argv[0]);
        return 2;
    }
    const char *shell = argv[1];
    int cols = argc >= 4 ? atoi(argv[2]) : 80;
    int rows = argc >= 4 ? atoi(argv[3]) : 24;
    if (cols <= 0 || cols > 1000) cols = 80;
    if (rows <= 0 || rows > 1000) rows = 24;

    /* 对端关闭管道时不要被 SIGPIPE 杀死，交给 write 返回 EPIPE 处理 */
    signal(SIGPIPE, SIG_IGN);

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_col = (unsigned short) cols;
    ws.ws_row = (unsigned short) rows;

    int master = -1;
    int slave = -1;
    if (openpty(&master, &slave, NULL, NULL, &ws) != 0) {
        fprintf(stderr, "androidhelp-pty: openpty failed: %s\n", strerror(errno));
        return 3;
    }

    pid_t pid = fork();
    if (pid < 0) {
        fprintf(stderr, "androidhelp-pty: fork failed: %s\n", strerror(errno));
        close(master);
        close(slave);
        return 4;
    }

    if (pid == 0) {
        /* 子进程：成为会话首进程并接管控制终端，然后 exec shell */
        close(master);
        setsid();
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);

        signal(SIGPIPE, SIG_DFL);
        signal(SIGHUP, SIG_DFL);
        signal(SIGCHLD, SIG_DFL);
        signal(SIGINT, SIG_DFL);

        setenv("TERM", "xterm-256color", 1);
        setenv("COLORTERM", "truecolor", 1);
        setenv("LANG", "en_US.UTF-8", 1);

        execl(shell, shell, (char *) NULL);
        dprintf(STDERR_FILENO, "androidhelp-pty: exec %s failed: %s\n", shell, strerror(errno));
        _exit(127);
    }

    /* 父进程（helper 主体） */
    close(slave);

    uint8_t *ctrl = (uint8_t *) malloc(MAX_CTRL_FRAME);
    if (ctrl == NULL) {
        fprintf(stderr, "androidhelp-pty: out of memory\n");
        kill(pid, SIGKILL);
        waitpid(pid, NULL, 0);
        close(master);
        return 5;
    }

    size_t ctrl_len = 0;
    int close_requested = 0;
    int stdin_open = 1;
    uint8_t buf[16384];

    for (;;) {
        struct pollfd fds[2];
        nfds_t nfds = 0;
        int master_idx;
        int stdin_idx = -1;

        fds[nfds].fd = master;
        fds[nfds].events = POLLIN;
        fds[nfds].revents = 0;
        master_idx = (int) nfds;
        nfds++;

        if (stdin_open) {
            fds[nfds].fd = STDIN_FILENO;
            fds[nfds].events = POLLIN;
            fds[nfds].revents = 0;
            stdin_idx = (int) nfds;
            nfds++;
        }

        int pr = poll(fds, nfds, -1);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }

        /* 1) 处理来自 App 的控制帧 */
        if (stdin_idx >= 0 && (fds[stdin_idx].revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            ssize_t n = read(STDIN_FILENO, ctrl + ctrl_len, MAX_CTRL_FRAME - ctrl_len);
            if (n > 0) {
                ctrl_len += (size_t) n;
            } else if (n == 0) {
                /* App 关闭了写端：按关闭会话处理 */
                stdin_open = 0;
                close_requested = 1;
            } else if (errno != EINTR && errno != EAGAIN) {
                stdin_open = 0;
                close_requested = 1;
            }

            size_t off = 0;
            while (off < ctrl_len) {
                uint8_t type = ctrl[off];
                if (type == CTRL_INPUT) {
                    if (ctrl_len - off < 5) break;
                    uint32_t len = get_u32(ctrl + off + 1);
                    if (len > MAX_CTRL_FRAME) {
                        fprintf(stderr, "androidhelp-pty: input frame too large (%u)\n", len);
                        close_requested = 1;
                        off = ctrl_len;
                        break;
                    }
                    if (ctrl_len - off < 5 + (size_t) len) break;
                    if (len > 0) {
                        /* master 写失败通常意味着子进程已退出，等主循环读端检测到即可 */
                        (void) write_all(master, ctrl + off + 5, len);
                    }
                    off += 5 + (size_t) len;
                } else if (type == CTRL_RESIZE) {
                    if (ctrl_len - off < 5) break;
                    struct winsize nws;
                    memset(&nws, 0, sizeof(nws));
                    unsigned short c = (unsigned short) (((unsigned) ctrl[off + 1] << 8) | ctrl[off + 2]);
                    unsigned short r = (unsigned short) (((unsigned) ctrl[off + 3] << 8) | ctrl[off + 4]);
                    if (c > 0 && r > 0) {
                        nws.ws_col = c;
                        nws.ws_row = r;
                        ioctl(master, TIOCSWINSZ, &nws);
                    }
                    off += 5;
                } else if (type == CTRL_CLOSE) {
                    close_requested = 1;
                    off = ctrl_len;
                    break;
                } else {
                    fprintf(stderr, "androidhelp-pty: unknown control frame type %u\n", (unsigned) type);
                    close_requested = 1;
                    off = ctrl_len;
                    break;
                }
            }
            if (off > 0) {
                memmove(ctrl, ctrl + off, ctrl_len - off);
                ctrl_len -= off;
            }
            if (close_requested) break;
        }

        /* 2) 读取 PTY 输出并转发给 App */
        if ((fds[master_idx].revents & (POLLIN | POLLHUP | POLLERR)) != 0) {
            ssize_t n = read(master, buf, sizeof(buf));
            if (n > 0) {
                if (send_output_frame(buf, (size_t) n) != 0) {
                    /* App 侧已断开，结束会话 */
                    break;
                }
            } else if (n == 0) {
                break;
            } else {
                if (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK) continue;
                /* EIO：从设备已全部关闭（子进程退出） */
                break;
            }
        }
    }

    free(ctrl);
    close(master);
    if (close_requested) {
        /* 关闭 PTY 后内核会发 SIGHUP，这里再主动补一次，确保子进程组退出 */
        kill(-pid, SIGHUP);
    }

    int status = 0;
    int reaped = 0;
    for (int i = 0; i < 60; i++) {
        pid_t w = waitpid(pid, &status, WNOHANG);
        if (w == pid) {
            reaped = 1;
            break;
        }
        if (w < 0) {
            reaped = 1;
            status = 0;
            break;
        }
        if (i == 10) kill(-pid, SIGTERM);
        if (i == 35) kill(-pid, SIGKILL);
        sleep_ms(50);
    }
    if (!reaped) {
        kill(-pid, SIGKILL);
        waitpid(pid, &status, 0);
    }

    int exit_code = 0;
    int signal_num = 0;
    if (WIFEXITED(status)) {
        exit_code = WEXITSTATUS(status);
    } else if (WIFSIGNALED(status)) {
        signal_num = WTERMSIG(status);
        exit_code = 128 + signal_num;
    }
    send_exit_frame(exit_code, signal_num);
    return 0;
}