#define _POSIX_C_SOURCE 200809L
#include <jni.h>
#include <errno.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <spawn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

extern char **environ;
static pid_t nvim_pid = -1;
static int nvim_stdin = -1, nvim_stdout = -1;
static pthread_t reader_thread;
static int reader_started;
static pthread_mutex_t write_mutex = PTHREAD_MUTEX_INITIALIZER;
static uint32_t next_request_id = 2;

static void close_fd(int *fd) { if (*fd >= 0) { (void)close(*fd); *fd = -1; } }
static void *drain_output(void *unused) {
  (void)unused;
  unsigned char buffer[8192];
  for (;;) {
    ssize_t n = read(nvim_stdout, buffer, sizeof(buffer));
    if (n > 0) continue;
    if (n < 0 && errno == EINTR) continue;
    break;
  }
  return NULL;
}
static void stop_nvim(void) {
  pthread_mutex_lock(&write_mutex);
  close_fd(&nvim_stdin);
  if (nvim_pid > 0) {
    (void)kill(nvim_pid, SIGTERM);
    (void)waitpid(nvim_pid, NULL, 0);
    nvim_pid = -1;
  }
  close_fd(&nvim_stdout);
  pthread_mutex_unlock(&write_mutex);
  if (reader_started) { (void)pthread_join(reader_thread, NULL); reader_started = 0; }
}
static int write_all(int fd, const unsigned char *data, size_t size) {
  size_t off = 0;
  while (off < size) {
    ssize_t n = write(fd, data + off, size - off);
    if (n < 0) { if (errno == EINTR) continue; return -1; }
    if (n == 0) return -1;
    off += (size_t)n;
  }
  return 0;
}
static jstring result_string(JNIEnv *env, const char *s) {
  return (*env)->NewStringUTF(env, s);
}
static size_t pack_string(unsigned char *out, const unsigned char *s, size_t n) {
  size_t p = 0;
  if (n <= 31) out[p++] = (unsigned char)(0xa0U | n);
  else if (n <= 255) { out[p++] = 0xd9; out[p++] = (unsigned char)n; }
  else if (n <= 65535) {
    out[p++] = 0xda; out[p++] = (unsigned char)(n >> 8); out[p++] = (unsigned char)n;
  } else {
    out[p++] = 0xdb; out[p++] = (unsigned char)(n >> 24);
    out[p++] = (unsigned char)(n >> 16); out[p++] = (unsigned char)(n >> 8);
    out[p++] = (unsigned char)n;
  }
  memcpy(out + p, s, n);
  return p + n;
}
/* Convert Java UTF-16 to standard UTF-8, including supplementary characters. */
static unsigned char *to_utf8(JNIEnv *env, jstring value, size_t *out_n) {
  jsize n = (*env)->GetStringLength(env, value);
  const jchar *src = (*env)->GetStringChars(env, value, NULL);
  if (!src) return NULL;
  unsigned char *out = malloc((size_t)n * 4U + 1U);
  if (!out) { (*env)->ReleaseStringChars(env, value, src); return NULL; }
  size_t p = 0;
  for (jsize i = 0; i < n; ++i) {
    uint32_t c = src[i];
    if (c >= 0xd800 && c <= 0xdbff && i + 1 < n &&
        src[i + 1] >= 0xdc00 && src[i + 1] <= 0xdfff)
      c = 0x10000 + ((c - 0xd800) << 10) + (src[++i] - 0xdc00);
    else if (c >= 0xd800 && c <= 0xdfff) c = 0xfffd;
    if (c <= 0x7f) out[p++] = (unsigned char)c;
    else if (c <= 0x7ff) {
      out[p++] = (unsigned char)(0xc0 | (c >> 6));
      out[p++] = (unsigned char)(0x80 | (c & 0x3f));
    } else if (c <= 0xffff) {
      out[p++] = (unsigned char)(0xe0 | (c >> 12));
      out[p++] = (unsigned char)(0x80 | ((c >> 6) & 0x3f));
      out[p++] = (unsigned char)(0x80 | (c & 0x3f));
    } else {
      out[p++] = (unsigned char)(0xf0 | (c >> 18));
      out[p++] = (unsigned char)(0x80 | ((c >> 12) & 0x3f));
      out[p++] = (unsigned char)(0x80 | ((c >> 6) & 0x3f));
      out[p++] = (unsigned char)(0x80 | (c & 0x3f));
    }
  }
  (*env)->ReleaseStringChars(env, value, src);
  *out_n = p;
  return out;
}

JNIEXPORT jstring JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeStart(
    JNIEnv *env, jobject activity, jstring executable, jstring runtime) {
  (void)activity;
  const char *exe = (*env)->GetStringUTFChars(env, executable, NULL);
  const char *rtp = (*env)->GetStringUTFChars(env, runtime, NULL);
  if (!exe || !rtp) {
    if (exe) (*env)->ReleaseStringUTFChars(env, executable, exe);
    if (rtp) (*env)->ReleaseStringUTFChars(env, runtime, rtp);
    return result_string(env, "Could not read Neovim paths");
  }
  stop_nvim();
  signal(SIGPIPE, SIG_IGN);
  int to_child[2] = {-1,-1}, from_child[2] = {-1,-1};
  posix_spawn_file_actions_t actions;
  int actions_ready = 0, error = 0;
  if (pipe(to_child) || pipe(from_child)) { error = errno; goto fail; }
  error = posix_spawn_file_actions_init(&actions);
  if (error) goto fail;
  actions_ready = 1;
  if ((error = posix_spawn_file_actions_adddup2(&actions,to_child[0],STDIN_FILENO))) goto fail;
  if ((error = posix_spawn_file_actions_adddup2(&actions,from_child[1],STDOUT_FILENO))) goto fail;
  (void)posix_spawn_file_actions_addclose(&actions,to_child[0]);
  (void)posix_spawn_file_actions_addclose(&actions,to_child[1]);
  (void)posix_spawn_file_actions_addclose(&actions,from_child[0]);
  (void)posix_spawn_file_actions_addclose(&actions,from_child[1]);
  char *const argv[] = {(char *)exe,(char *)"--embed",(char *)"-u",(char *)"NONE",
                        (char *)"-i",(char *)"NONE",NULL};
  if (setenv("VIMRUNTIME",rtp,1)) { error = errno; goto fail; }
  error = posix_spawn(&nvim_pid,exe,&actions,NULL,argv,environ);
  if (error) { nvim_pid = -1; goto fail; }
  close(to_child[0]); to_child[0] = -1;
  close(from_child[1]); from_child[1] = -1;
  nvim_stdin = to_child[1]; to_child[1] = -1;
  nvim_stdout = from_child[0]; from_child[0] = -1;
  static const unsigned char request[] = {
    0x94,0x00,0x01,0xd9,0x11,'n','v','i','m','_','g','e','t','_','a','p','i','_','i','n','f','o',0x90
  };
  if (write_all(nvim_stdin,request,sizeof(request))) { error = EIO; stop_nvim(); goto fail; }
  struct pollfd pfd = {.fd=nvim_stdout,.events=POLLIN};
  int ready;
  do { ready = poll(&pfd,1,5000); } while (ready < 0 && errno == EINTR);
  if (ready <= 0) { error = ready == 0 ? ETIMEDOUT : errno; stop_nvim(); goto fail; }
  unsigned char header[2]; size_t have = 0;
  while (have < 2) {
    ssize_t n = read(nvim_stdout,header+have,2-have);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) { error = n == 0 ? EPIPE : errno; stop_nvim(); goto fail; }
    have += (size_t)n;
  }
  if (header[0] != 0x94 || header[1] != 0x01) { error = EPROTO; stop_nvim(); goto fail; }
  if (pthread_create(&reader_thread,NULL,drain_output,NULL)) {
    error = EAGAIN; stop_nvim(); goto fail;
  }
  reader_started = 1;
  if (actions_ready) (void)posix_spawn_file_actions_destroy(&actions);
  (*env)->ReleaseStringUTFChars(env,executable,exe);
  (*env)->ReleaseStringUTFChars(env,runtime,rtp);
  return result_string(env,"Neovim started. RPC input channel is ready.");
fail:
  if (actions_ready) (void)posix_spawn_file_actions_destroy(&actions);
  close_fd(&to_child[0]); close_fd(&to_child[1]);
  close_fd(&from_child[0]); close_fd(&from_child[1]);
  if (nvim_pid > 0) stop_nvim();
  (*env)->ReleaseStringUTFChars(env,executable,exe);
  (*env)->ReleaseStringUTFChars(env,runtime,rtp);
  char message[160];
  (void)snprintf(message,sizeof(message),"Neovim RPC startup failed (%d): %s",error,strerror(error));
  return result_string(env,message);
}

JNIEXPORT jboolean JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeInput(JNIEnv *env,jobject activity,jstring input) {
  (void)activity;
  size_t text_n = 0;
  unsigned char *text = to_utf8(env,input,&text_n);
  if (!text) return JNI_FALSE;
  unsigned char *msg = malloc(text_n + 32U);
  if (!msg) { free(text); return JNI_FALSE; }
  size_t p = 0;
  msg[p++] = 0x94; msg[p++] = 0x00;
  msg[p++] = 0xce;
  size_t id_offset = p;
  p += 4;
  msg[p++] = 0xaa; memcpy(msg+p,"nvim_input",10); p += 10;
  msg[p++] = 0x91; p += pack_string(msg+p,text,text_n);
  pthread_mutex_lock(&write_mutex);
  uint32_t id = next_request_id++;
  msg[id_offset] = (unsigned char)(id >> 24);
  msg[id_offset + 1] = (unsigned char)(id >> 16);
  msg[id_offset + 2] = (unsigned char)(id >> 8);
  msg[id_offset + 3] = (unsigned char)id;
  int result = nvim_stdin >= 0 ? write_all(nvim_stdin,msg,p) : -1;
  pthread_mutex_unlock(&write_mutex);
  free(msg); free(text);
  return result == 0 ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeStop(JNIEnv *env,jobject activity) {
  (void)env; (void)activity; stop_nvim();
}
