#define _POSIX_C_SOURCE 200809L
#include <jni.h>
#include <errno.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;
static pid_t nvim_pid = -1;
static int nvim_stdin = -1;
static int nvim_stdout = -1;

static void close_fd(int *fd) {
  if (*fd >= 0) { (void)close(*fd); *fd = -1; }
}
static void stop_nvim(void) {
  close_fd(&nvim_stdin);
  close_fd(&nvim_stdout);
  if (nvim_pid > 0) {
    (void)kill(nvim_pid, SIGTERM);
    (void)waitpid(nvim_pid, NULL, 0);
    nvim_pid = -1;
  }
}
static int write_all(int fd, const unsigned char *data, size_t size) {
  size_t offset = 0;
  while (offset < size) {
    ssize_t n = write(fd, data + offset, size - offset);
    if (n < 0) { if (errno == EINTR) continue; return -1; }
    if (n == 0) return -1;
    offset += (size_t)n;
  }
  return 0;
}
static jstring result_string(JNIEnv *env, const char *s) {
  return (*env)->NewStringUTF(env, s);
}

JNIEXPORT jstring JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeStart(
    JNIEnv *env, jobject activity, jstring executable, jstring runtime) {
  (void)activity;
  const char *exe = (*env)->GetStringUTFChars(env, executable, NULL);
  const char *rtp = (*env)->GetStringUTFChars(env, runtime, NULL);
  if (exe == NULL || rtp == NULL) {
    if (exe) (*env)->ReleaseStringUTFChars(env, executable, exe);
    if (rtp) (*env)->ReleaseStringUTFChars(env, runtime, rtp);
    return result_string(env, "Could not read Neovim paths");
  }

  stop_nvim();
  int to_child[2] = {-1, -1}, from_child[2] = {-1, -1};
  posix_spawn_file_actions_t actions;
  int actions_ready = 0, error = 0;

  if (pipe(to_child) != 0 || pipe(from_child) != 0) {
    error = errno;
    goto fail;
  }
  error = posix_spawn_file_actions_init(&actions);
  if (error != 0) goto fail;
  actions_ready = 1;

  if ((error = posix_spawn_file_actions_adddup2(&actions, to_child[0], STDIN_FILENO)) != 0) goto fail;
  if ((error = posix_spawn_file_actions_adddup2(&actions, from_child[1], STDOUT_FILENO)) != 0) goto fail;
  if ((error = posix_spawn_file_actions_adddup2(&actions, from_child[1], STDERR_FILENO)) != 0) goto fail;
  (void)posix_spawn_file_actions_addclose(&actions, to_child[0]);
  (void)posix_spawn_file_actions_addclose(&actions, to_child[1]);
  (void)posix_spawn_file_actions_addclose(&actions, from_child[0]);
  (void)posix_spawn_file_actions_addclose(&actions, from_child[1]);

  char *const argv[] = {(char *)exe, (char *)"--embed",
                        (char *)"-u", (char *)"NONE",
                        (char *)"-i", (char *)"NONE", NULL};
  if (setenv("VIMRUNTIME", rtp, 1) != 0) { error = errno; goto fail; }
  error = posix_spawn(&nvim_pid, exe, &actions, NULL, argv, environ);
  if (error != 0) { nvim_pid = -1; goto fail; }

  close(to_child[0]); to_child[0] = -1;
  close(from_child[1]); from_child[1] = -1;
  nvim_stdin = to_child[1]; to_child[1] = -1;
  nvim_stdout = from_child[0]; from_child[0] = -1;

  /* [0, 1, "nvim_get_api_info", []] */
  static const unsigned char request[] = {
    0x94, 0x00, 0x01, 0xd9, 0x11,
    'n','v','i','m','_','g','e','t','_','a','p','i','_','i','n','f','o', 0x90
  };
  if (write_all(nvim_stdin, request, sizeof(request)) != 0) {
    error = errno ? errno : EIO; stop_nvim(); goto fail;
  }

  struct pollfd pfd = {.fd = nvim_stdout, .events = POLLIN};
  int ready;
  do { ready = poll(&pfd, 1, 5000); } while (ready < 0 && errno == EINTR);
  if (ready <= 0) {
    error = ready == 0 ? ETIMEDOUT : errno; stop_nvim(); goto fail;
  }

  unsigned char header[2];
  size_t have = 0;
  while (have < sizeof(header)) {
    ssize_t n = read(nvim_stdout, header + have, sizeof(header) - have);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) { error = n == 0 ? EPIPE : errno; stop_nvim(); goto fail; }
    have += (size_t)n;
  }
  if (header[0] != 0x94 || header[1] != 0x01) {
    error = EPROTO; stop_nvim(); goto fail;
  }

  if (actions_ready) (void)posix_spawn_file_actions_destroy(&actions);
  (*env)->ReleaseStringUTFChars(env, executable, exe);
  (*env)->ReleaseStringUTFChars(env, runtime, rtp);
  return result_string(env, "Neovim 0.13.0 started. MessagePack-RPC handshake successful.");

fail:
  if (actions_ready) (void)posix_spawn_file_actions_destroy(&actions);
  close_fd(&to_child[0]); close_fd(&to_child[1]);
  close_fd(&from_child[0]); close_fd(&from_child[1]);
  if (nvim_pid > 0) stop_nvim();
  (*env)->ReleaseStringUTFChars(env, executable, exe);
  (*env)->ReleaseStringUTFChars(env, runtime, rtp);
  char message[160];
  (void)snprintf(message, sizeof(message), "Neovim RPC startup failed (%d): %s",
                 error, strerror(error));
  return result_string(env, message);
}

JNIEXPORT void JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeStop(JNIEnv *env, jobject activity) {
  (void)env; (void)activity; stop_nvim();
}
