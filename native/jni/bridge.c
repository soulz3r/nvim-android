#define _GNU_SOURCE
#define _POSIX_C_SOURCE 200809L
#include <jni.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <poll.h>
#include <signal.h>
#include <spawn.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

extern char **environ;

static JavaVM *java_vm;
static jobject java_activity;
static jmethodID on_nvim_data;
static jmethodID on_nvim_exit;
static atomic_int stopping = ATOMIC_VAR_INIT(1);

static pid_t nvim_pid = -1;
static int nvim_stdin = -1;
static int nvim_stdout = -1;
static pthread_t reader_thread;
static int reader_started;
static int ui_attached;
static int ui_columns;
static int ui_rows;
static uint32_t next_request_id = 1;
static pthread_mutex_t write_mutex = PTHREAD_MUTEX_INITIALIZER;

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
  (void)reserved;
  java_vm = vm;
  return JNI_VERSION_1_6;
}

static int environment_key_matches(const char *entry, const char *key) {
  size_t length = strlen(key);
  return strncmp(entry, key, length) == 0 && entry[length] == '=';
}

static char *make_environment_entry(const char *key, const char *value) {
  size_t key_length = strlen(key);
  size_t value_length = strlen(value);
  if (key_length > SIZE_MAX - value_length - 2U) {
    return NULL;
  }

  char *entry = malloc(key_length + value_length + 2U);
  if (entry == NULL) {
    return NULL;
  }
  memcpy(entry, key, key_length);
  entry[key_length] = '=';
  memcpy(entry + key_length + 1U, value, value_length + 1U);
  return entry;
}

static void free_environment(char **environment) {
  if (environment == NULL) {
    return;
  }
  for (size_t index = 0; environment[index] != NULL; ++index) {
    free(environment[index]);
  }
  free(environment);
}

static char **build_child_environment(const char *runtime, const char *home,
                                      const char *xdg_config,
                                      const char *xdg_data,
                                      const char *xdg_state,
                                      const char *xdg_cache,
                                      const char *clipboard_directory) {
  static const char *const overridden_keys[] = {
    "VIMRUNTIME", "HOME", "XDG_CONFIG_HOME", "XDG_DATA_HOME",
    "XDG_STATE_HOME", "XDG_CACHE_HOME", "NVIM_ANDROID_CLIPBOARD_DIR"
  };
  const size_t override_count =
      sizeof(overridden_keys) / sizeof(overridden_keys[0]);

  size_t source_count = 0;
  while (environ[source_count] != NULL) {
    ++source_count;
  }

  char **environment = calloc(source_count + override_count + 1U,
                              sizeof(*environment));
  if (environment == NULL) {
    return NULL;
  }

  size_t destination = 0;
  for (size_t index = 0; index < source_count; ++index) {
    int overridden = 0;
    for (size_t key = 0; key < override_count; ++key) {
      if (environment_key_matches(environ[index], overridden_keys[key])) {
        overridden = 1;
        break;
      }
    }
    if (overridden) {
      continue;
    }

    environment[destination] = strdup(environ[index]);
    if (environment[destination] == NULL) {
      free_environment(environment);
      return NULL;
    }
    ++destination;
  }

  const char *values[] = {
    runtime, home, xdg_config, xdg_data, xdg_state, xdg_cache,
    clipboard_directory
  };
  for (size_t index = 0; index < override_count; ++index) {
    environment[destination] =
        make_environment_entry(overridden_keys[index], values[index]);
    if (environment[destination] == NULL) {
      free_environment(environment);
      return NULL;
    }
    ++destination;
  }

  environment[destination] = NULL;
  return environment;
}

static void close_fd(int *fd) {
  if (*fd >= 0) {
    (void)close(*fd);
    *fd = -1;
  }
}

static int write_all(int fd, const unsigned char *data, size_t size) {
  size_t offset = 0;
  while (offset < size) {
    ssize_t written = write(fd, data + offset, size - offset);
    if (written < 0) {
      if (errno == EINTR) {
        continue;
      }
      return -1;
    }
    if (written == 0) {
      return -1;
    }
    offset += (size_t)written;
  }
  return 0;
}

static size_t pack_uint(unsigned char *out, uint32_t value) {
  if (value <= 0x7fU) {
    out[0] = (unsigned char)value;
    return 1;
  }
  if (value <= 0xffU) {
    out[0] = 0xcc;
    out[1] = (unsigned char)value;
    return 2;
  }
  if (value <= 0xffffU) {
    out[0] = 0xcd;
    out[1] = (unsigned char)(value >> 8);
    out[2] = (unsigned char)value;
    return 3;
  }
  out[0] = 0xce;
  out[1] = (unsigned char)(value >> 24);
  out[2] = (unsigned char)(value >> 16);
  out[3] = (unsigned char)(value >> 8);
  out[4] = (unsigned char)value;
  return 5;
}

static size_t pack_string(unsigned char *out, const char *value, size_t length) {
  size_t offset = 0;
  if (length <= 31U) {
    out[offset++] = (unsigned char)(0xa0U | (unsigned char)length);
  } else if (length <= 255U) {
    out[offset++] = 0xd9;
    out[offset++] = (unsigned char)length;
  } else if (length <= 65535U) {
    out[offset++] = 0xda;
    out[offset++] = (unsigned char)(length >> 8);
    out[offset++] = (unsigned char)length;
  } else {
    out[offset++] = 0xdb;
    out[offset++] = (unsigned char)(length >> 24);
    out[offset++] = (unsigned char)(length >> 16);
    out[offset++] = (unsigned char)(length >> 8);
    out[offset++] = (unsigned char)length;
  }
  memcpy(out + offset, value, length);
  return offset + length;
}

static int send_ui_attach_locked(int columns, int rows) {
  unsigned char message[256];
  size_t p = 0;
  message[p++] = 0x94; /* RPC request: [0, id, method, params] */
  message[p++] = 0x00;
  p += pack_uint(message + p, next_request_id++);
  p += pack_string(message + p, "nvim_ui_attach", 14);
  message[p++] = 0x93; /* [width, height, options] */
  p += pack_uint(message + p, (uint32_t)columns);
  p += pack_uint(message + p, (uint32_t)rows);
  message[p++] = 0x85; /* RGB, linegrid, multigrid, popupmenu and cmdline. */
  p += pack_string(message + p, "rgb", 3);
  message[p++] = 0xc3;
  p += pack_string(message + p, "ext_linegrid", 12);
  message[p++] = 0xc3;
  p += pack_string(message + p, "ext_multigrid", 13);
  message[p++] = 0xc3;
  p += pack_string(message + p, "ext_popupmenu", 13);
  message[p++] = 0xc3;
  p += pack_string(message + p, "ext_cmdline", 11);
  message[p++] = 0xc3;
  return write_all(nvim_stdin, message, p);
}

static int send_ui_resize_locked(int columns, int rows) {
  unsigned char message[128];
  size_t p = 0;
  message[p++] = 0x94;
  message[p++] = 0x00;
  p += pack_uint(message + p, next_request_id++);
  p += pack_string(message + p, "nvim_ui_try_resize", 18);
  message[p++] = 0x92;
  p += pack_uint(message + p, (uint32_t)columns);
  p += pack_uint(message + p, (uint32_t)rows);
  return write_all(nvim_stdin, message, p);
}

static void *read_nvim_output(void *unused) {
  (void)unused;
  JNIEnv *env = NULL;
  int attached_here = 0;
  if (java_vm == NULL) {
    return NULL;
  }
  jint attach_result = (*java_vm)->GetEnv(java_vm, (void **)&env, JNI_VERSION_1_6);
  if (attach_result == JNI_EDETACHED) {
    if ((*java_vm)->AttachCurrentThread(java_vm, &env, NULL) != JNI_OK) {
      return NULL;
    }
    attached_here = 1;
  } else if (attach_result != JNI_OK) {
    return NULL;
  }

  unsigned char buffer[8192];
  struct pollfd output_poll = {
    .fd = nvim_stdout,
    .events = POLLIN | POLLHUP,
    .revents = 0
  };
  while (!atomic_load(&stopping)) {
    int ready = poll(&output_poll, 1, 100);
    if (ready < 0) {
      if (errno == EINTR) {
        continue;
      }
      break;
    }
    if (ready == 0) {
      continue;
    }
    if (output_poll.revents & POLLNVAL) {
      break;
    }
    if ((output_poll.revents & (POLLIN | POLLHUP | POLLERR)) == 0) {
      continue;
    }

    ssize_t count = read(nvim_stdout, buffer, sizeof(buffer));
    if (count < 0 && errno == EINTR) {
      continue;
    }
    if (count <= 0) {
      break;
    }
    if (java_activity == NULL || on_nvim_data == NULL) {
      continue;
    }

    jbyteArray chunk = (*env)->NewByteArray(env, (jsize)count);
    if (chunk == NULL) {
      if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
      }
      continue;
    }
    (*env)->SetByteArrayRegion(env, chunk, 0, (jsize)count, (const jbyte *)buffer);
    if (!(*env)->ExceptionCheck(env)) {
      (*env)->CallVoidMethod(env, java_activity, on_nvim_data, chunk);
    }
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, chunk);
  }

  if (atomic_load(&stopping) == 0 && java_activity != NULL && on_nvim_exit != NULL) {
    (*env)->CallVoidMethod(env, java_activity, on_nvim_exit);
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionClear(env);
    }
  }
  if (attached_here) {
    (void)(*java_vm)->DetachCurrentThread(java_vm);
  }
  return NULL;
}

static int wait_for_child(pid_t pid, long timeout_ms) {
  struct timespec deadline;
  struct timespec now;
  const struct timespec interval = {0, 10L * 1000L * 1000L};

  if (clock_gettime(CLOCK_MONOTONIC, &deadline) != 0) {
    return -1;
  }
  deadline.tv_sec += timeout_ms / 1000L;
  deadline.tv_nsec += (timeout_ms % 1000L) * 1000000L;
  if (deadline.tv_nsec >= 1000000000L) {
    deadline.tv_sec += 1;
    deadline.tv_nsec -= 1000000000L;
  }

  for (;;) {
    pid_t result = waitpid(pid, NULL, WNOHANG);
    if (result == pid || (result < 0 && errno == ECHILD)) {
      return 0;
    }
    if (result < 0 && errno != EINTR) {
      return -1;
    }
    if (clock_gettime(CLOCK_MONOTONIC, &now) != 0) {
      return -1;
    }
    if (now.tv_sec > deadline.tv_sec
        || (now.tv_sec == deadline.tv_sec && now.tv_nsec >= deadline.tv_nsec)) {
      return 1;
    }

    struct timespec remaining = interval;
    while (nanosleep(&remaining, &remaining) != 0 && errno == EINTR) {
    }
  }
}

static void terminate_child(pid_t pid) {
  if (pid <= 0 || wait_for_child(pid, 200) == 0) {
    return;
  }

  (void)kill(pid, SIGTERM);
  if (wait_for_child(pid, 500) == 0) {
    return;
  }

  (void)kill(pid, SIGKILL);
  while (waitpid(pid, NULL, 0) < 0 && errno == EINTR) {
  }
}

static void stop_nvim(void) {
  atomic_store(&stopping, 1);
  pthread_mutex_lock(&write_mutex);
  ui_attached = 0;
  ui_columns = 0;
  ui_rows = 0;
  close_fd(&nvim_stdin);
  if (nvim_pid > 0) {
    pid_t child = nvim_pid;
    nvim_pid = -1;
    terminate_child(child);
  }
  pthread_mutex_unlock(&write_mutex);

  if (reader_started) {
    (void)pthread_join(reader_thread, NULL);
    reader_started = 0;
  }

  close_fd(&nvim_stdout);
  if (java_activity != NULL && java_vm != NULL) {
    JNIEnv *env = NULL;
    jint state = (*java_vm)->GetEnv(java_vm, (void **)&env, JNI_VERSION_1_6);
    if (state == JNI_OK) {
      (*env)->DeleteGlobalRef(env, java_activity);
    }
    java_activity = NULL;
    on_nvim_data = NULL;
    on_nvim_exit = NULL;
  }
}

JNIEXPORT jstring JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeStart(
    JNIEnv *env, jobject activity, jstring executable, jstring runtime,
    jstring home_directory, jstring clipboard_directory) {
  stop_nvim();

  const char *exe = (*env)->GetStringUTFChars(env, executable, NULL);
  const char *rtp = (*env)->GetStringUTFChars(env, runtime, NULL);
  const char *home = (*env)->GetStringUTFChars(env, home_directory, NULL);
  const char *clipboard = (*env)->GetStringUTFChars(
      env, clipboard_directory, NULL);
  if (exe == NULL || rtp == NULL || home == NULL || clipboard == NULL) {
    if (exe != NULL) {
      (*env)->ReleaseStringUTFChars(env, executable, exe);
    }
    if (rtp != NULL) {
      (*env)->ReleaseStringUTFChars(env, runtime, rtp);
    }
    if (home != NULL) {
      (*env)->ReleaseStringUTFChars(env, home_directory, home);
    }
    if (clipboard != NULL) {
      (*env)->ReleaseStringUTFChars(env, clipboard_directory, clipboard);
    }
    return (*env)->NewStringUTF(env, "Could not read Neovim paths");
  }

  jclass activity_class = (*env)->GetObjectClass(env, activity);
  on_nvim_data = (*env)->GetMethodID(env, activity_class, "onNvimData", "([B)V");
  on_nvim_exit = (*env)->GetMethodID(env, activity_class, "onNvimExit", "()V");
  (*env)->DeleteLocalRef(env, activity_class);
  if (on_nvim_data == NULL || on_nvim_exit == NULL) {
    (*env)->ReleaseStringUTFChars(env, executable, exe);
    (*env)->ReleaseStringUTFChars(env, runtime, rtp);
    (*env)->ReleaseStringUTFChars(env, home_directory, home);
    (*env)->ReleaseStringUTFChars(env, clipboard_directory, clipboard);
    return (*env)->NewStringUTF(env, "Missing Android Neovim data callback");
  }
  java_activity = (*env)->NewGlobalRef(env, activity);
  if (java_activity == NULL) {
    on_nvim_data = NULL;
    (*env)->ReleaseStringUTFChars(env, executable, exe);
    (*env)->ReleaseStringUTFChars(env, runtime, rtp);
    (*env)->ReleaseStringUTFChars(env, home_directory, home);
    (*env)->ReleaseStringUTFChars(env, clipboard_directory, clipboard);
    return (*env)->NewStringUTF(env, "Could not retain Android activity");
  }

  atomic_store(&stopping, 0);
  (void)signal(SIGPIPE, SIG_IGN);
  int to_child[2] = {-1, -1};
  int from_child[2] = {-1, -1};
  posix_spawn_file_actions_t actions;
  int actions_ready = 0;
  int error = 0;
  char **child_environment = NULL;
  char *cd_command = NULL;

  if (pipe2(to_child, O_CLOEXEC) != 0 || pipe2(from_child, O_CLOEXEC) != 0) {
    error = errno;
    goto fail;
  }

  error = posix_spawn_file_actions_init(&actions);
  if (error != 0) {
    goto fail;
  }
  actions_ready = 1;

  error = posix_spawn_file_actions_adddup2(&actions, to_child[0], STDIN_FILENO);
  if (error != 0) {
    goto fail;
  }
  error = posix_spawn_file_actions_adddup2(&actions, from_child[1], STDOUT_FILENO);
  if (error != 0) {
    goto fail;
  }
  error = posix_spawn_file_actions_addclose(&actions, to_child[0]);
  if (error != 0) {
    goto fail;
  }
  error = posix_spawn_file_actions_addclose(&actions, to_child[1]);
  if (error != 0) {
    goto fail;
  }
  error = posix_spawn_file_actions_addclose(&actions, from_child[0]);
  if (error != 0) {
    goto fail;
  }
  error = posix_spawn_file_actions_addclose(&actions, from_child[1]);
  if (error != 0) {
    goto fail;
  }

  char xdg_config[4096];
  char xdg_data[4096];
  char xdg_state[4096];
  char xdg_cache[4096];
  if (snprintf(xdg_config, sizeof(xdg_config), "%s/.config", home)
          >= (int)sizeof(xdg_config)
      || snprintf(xdg_data, sizeof(xdg_data), "%s/.local/share", home)
          >= (int)sizeof(xdg_data)
      || snprintf(xdg_state, sizeof(xdg_state), "%s/.local/state", home)
          >= (int)sizeof(xdg_state)
      || snprintf(xdg_cache, sizeof(xdg_cache), "%s/.cache", home)
          >= (int)sizeof(xdg_cache)) {
    error = ENAMETOOLONG;
    goto fail;
  }

  child_environment = build_child_environment(
      rtp, home, xdg_config, xdg_data, xdg_state, xdg_cache, clipboard);
  if (child_environment == NULL) {
    error = ENOMEM;
    goto fail;
  }

  size_t home_length = strlen(home);
  if (home_length > SIZE_MAX - sizeof("cd ")) {
    error = ENAMETOOLONG;
    goto fail;
  }
  cd_command = malloc(home_length + sizeof("cd "));
  if (cd_command == NULL) {
    error = ENOMEM;
    goto fail;
  }
  (void)snprintf(cd_command, home_length + sizeof("cd "), "cd %s", home);

  char *const argv[] = {
    (char *)exe, (char *)"--embed",
    (char *)"--cmd", (char *)"set mouse=a",
    (char *)"--cmd", cd_command,
    (char *)"--cmd",
    (char *)"lua local p=vim.env.NVIM_ANDROID_CLIPBOARD_DIR .. '/provider.lua'; if vim.fn.filereadable(p)==1 then dofile(p) end",
    NULL
  };
  error = posix_spawn(&nvim_pid, exe, &actions, NULL, argv, child_environment);
  free_environment(child_environment);
  child_environment = NULL;
  free(cd_command);
  cd_command = NULL;
  if (error != 0) {
    nvim_pid = -1;
    goto fail;
  }

  close_fd(&to_child[0]);
  close_fd(&from_child[1]);
  nvim_stdin = to_child[1];
  to_child[1] = -1;
  nvim_stdout = from_child[0];
  from_child[0] = -1;
  next_request_id = 1;

  if (actions_ready) {
    (void)posix_spawn_file_actions_destroy(&actions);
    actions_ready = 0;
  }
  if (pthread_create(&reader_thread, NULL, read_nvim_output, NULL) != 0) {
    error = EAGAIN;
    goto fail;
  }
  reader_started = 1;

  (*env)->ReleaseStringUTFChars(env, executable, exe);
  (*env)->ReleaseStringUTFChars(env, runtime, rtp);
  (*env)->ReleaseStringUTFChars(env, home_directory, home);
  (*env)->ReleaseStringUTFChars(env, clipboard_directory, clipboard);
  return (*env)->NewStringUTF(env, "Neovim process started");
fail:
  free_environment(child_environment);
  free(cd_command);
  if (actions_ready) {
    (void)posix_spawn_file_actions_destroy(&actions);
  }
  close_fd(&to_child[0]);
  close_fd(&to_child[1]);
  close_fd(&from_child[0]);
  close_fd(&from_child[1]);
  stop_nvim();
  (*env)->ReleaseStringUTFChars(env, executable, exe);
  (*env)->ReleaseStringUTFChars(env, runtime, rtp);
  (*env)->ReleaseStringUTFChars(env, home_directory, home);
  (*env)->ReleaseStringUTFChars(env, clipboard_directory, clipboard);
  char message[160];
  (void)snprintf(message, sizeof(message),
                 "Neovim startup failed (%d): %s", error, strerror(error));
  return (*env)->NewStringUTF(env, message);
}

JNIEXPORT jboolean JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeUiAttach(
    JNIEnv *env, jobject activity, jint columns, jint rows) {
  (void)env;
  (void)activity;
  if (columns < 1 || rows < 1) {
    return JNI_FALSE;
  }
  pthread_mutex_lock(&write_mutex);
  if (nvim_stdin < 0) {
    pthread_mutex_unlock(&write_mutex);
    return JNI_FALSE;
  }

  int result;
  if (!ui_attached) {
    result = send_ui_attach_locked(columns, rows);
    if (result == 0) {
      ui_attached = 1;
      ui_columns = columns;
      ui_rows = rows;
    }
  } else if (columns != ui_columns || rows != ui_rows) {
    result = send_ui_resize_locked(columns, rows);
    if (result == 0) {
      ui_columns = columns;
      ui_rows = rows;
    }
  } else {
    result = 0;
  }
  pthread_mutex_unlock(&write_mutex);
  return result == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeInput(
    JNIEnv *env, jobject activity, jstring input) {
  (void)activity;
  jsize chars = (*env)->GetStringLength(env, input);
  const jchar *source = (*env)->GetStringChars(env, input, NULL);
  if (source == NULL) {
    return JNI_FALSE;
  }

  size_t capacity = (size_t)chars * 4U + 64U;
  unsigned char *utf8 = malloc(capacity);
  unsigned char *message = malloc(capacity + 32U);
  if (utf8 == NULL || message == NULL) {
    free(utf8);
    free(message);
    (*env)->ReleaseStringChars(env, input, source);
    return JNI_FALSE;
  }

  size_t text_size = 0;
  for (jsize i = 0; i < chars; ++i) {
    uint32_t codepoint = source[i];
    if (codepoint >= 0xd800U && codepoint <= 0xdbffU && i + 1 < chars
        && source[i + 1] >= 0xdc00U && source[i + 1] <= 0xdfffU) {
      codepoint = 0x10000U + ((codepoint - 0xd800U) << 10)
                  + ((uint32_t)source[++i] - 0xdc00U);
    } else if (codepoint >= 0xd800U && codepoint <= 0xdfffU) {
      codepoint = 0xfffdU;
    }

    if (codepoint <= 0x7fU) {
      utf8[text_size++] = (unsigned char)codepoint;
    } else if (codepoint <= 0x7ffU) {
      utf8[text_size++] = (unsigned char)(0xc0U | (codepoint >> 6));
      utf8[text_size++] = (unsigned char)(0x80U | (codepoint & 0x3fU));
    } else if (codepoint <= 0xffffU) {
      utf8[text_size++] = (unsigned char)(0xe0U | (codepoint >> 12));
      utf8[text_size++] = (unsigned char)(0x80U | ((codepoint >> 6) & 0x3fU));
      utf8[text_size++] = (unsigned char)(0x80U | (codepoint & 0x3fU));
    } else {
      utf8[text_size++] = (unsigned char)(0xf0U | (codepoint >> 18));
      utf8[text_size++] = (unsigned char)(0x80U | ((codepoint >> 12) & 0x3fU));
      utf8[text_size++] = (unsigned char)(0x80U | ((codepoint >> 6) & 0x3fU));
      utf8[text_size++] = (unsigned char)(0x80U | (codepoint & 0x3fU));
    }
  }
  (*env)->ReleaseStringChars(env, input, source);

  size_t p = 0;
  message[p++] = 0x94;
  message[p++] = 0x00;
  message[p++] = 0xce;
  size_t id_offset = p;
  p += 4;
  message[p++] = 0xaa;
  memcpy(message + p, "nvim_input", 10);
  p += 10;
  message[p++] = 0x91;
  if (text_size <= 31U) {
    message[p++] = (unsigned char)(0xa0U | (unsigned char)text_size);
  } else if (text_size <= 255U) {
    message[p++] = 0xd9;
    message[p++] = (unsigned char)text_size;
  } else if (text_size <= 65535U) {
    message[p++] = 0xda;
    message[p++] = (unsigned char)(text_size >> 8);
    message[p++] = (unsigned char)text_size;
  } else {
    message[p++] = 0xdb;
    message[p++] = (unsigned char)(text_size >> 24);
    message[p++] = (unsigned char)(text_size >> 16);
    message[p++] = (unsigned char)(text_size >> 8);
    message[p++] = (unsigned char)text_size;
  }
  memcpy(message + p, utf8, text_size);
  p += text_size;

  pthread_mutex_lock(&write_mutex);
  uint32_t request_id = next_request_id++;
  message[id_offset] = (unsigned char)(request_id >> 24);
  message[id_offset + 1] = (unsigned char)(request_id >> 16);
  message[id_offset + 2] = (unsigned char)(request_id >> 8);
  message[id_offset + 3] = (unsigned char)request_id;
  int result = nvim_stdin >= 0 && ui_attached
      ? write_all(nvim_stdin, message, p) : -1;
  pthread_mutex_unlock(&write_mutex);

  free(message);
  free(utf8);
  return result == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeMouse(
    JNIEnv *env, jobject activity, jstring button, jstring action,
    jstring modifiers, jint grid, jint row, jint column) {
  (void)activity;
  const char *button_text = (*env)->GetStringUTFChars(env, button, NULL);
  const char *action_text = (*env)->GetStringUTFChars(env, action, NULL);
  const char *modifier_text = (*env)->GetStringUTFChars(env, modifiers, NULL);
  if (button_text == NULL || action_text == NULL || modifier_text == NULL) {
    if (button_text != NULL) {
      (*env)->ReleaseStringUTFChars(env, button, button_text);
    }
    if (action_text != NULL) {
      (*env)->ReleaseStringUTFChars(env, action, action_text);
    }
    if (modifier_text != NULL) {
      (*env)->ReleaseStringUTFChars(env, modifiers, modifier_text);
    }
    return JNI_FALSE;
  }

  unsigned char message[256];
  size_t p = 0;
  message[p++] = 0x94;
  message[p++] = 0x00;
  message[p++] = 0xce;
  size_t id_offset = p;
  p += 4;
  p += pack_string(message + p, "nvim_input_mouse", 16);
  message[p++] = 0x96;
  p += pack_string(message + p, button_text, strlen(button_text));
  p += pack_string(message + p, action_text, strlen(action_text));
  p += pack_string(message + p, modifier_text, strlen(modifier_text));
  p += pack_uint(message + p, (uint32_t)grid);
  p += pack_uint(message + p, (uint32_t)row);
  p += pack_uint(message + p, (uint32_t)column);

  pthread_mutex_lock(&write_mutex);
  uint32_t request_id = next_request_id++;
  message[id_offset] = (unsigned char)(request_id >> 24);
  message[id_offset + 1] = (unsigned char)(request_id >> 16);
  message[id_offset + 2] = (unsigned char)(request_id >> 8);
  message[id_offset + 3] = (unsigned char)request_id;
  int result = nvim_stdin >= 0 && ui_attached
      ? write_all(nvim_stdin, message, p) : -1;
  pthread_mutex_unlock(&write_mutex);

  (*env)->ReleaseStringUTFChars(env, button, button_text);
  (*env)->ReleaseStringUTFChars(env, action, action_text);
  (*env)->ReleaseStringUTFChars(env, modifiers, modifier_text);
  return result == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeUiFocus(
    JNIEnv *env, jobject activity, jboolean gained) {
  (void)env;
  (void)activity;

  unsigned char message[128];
  size_t p = 0;
  message[p++] = 0x94;
  message[p++] = 0x00;
  message[p++] = 0xce;
  size_t id_offset = p;
  p += 4;
  p += pack_string(message + p, "nvim_ui_set_focus", 17);
  message[p++] = 0x91;
  message[p++] = gained ? 0xc3 : 0xc2;

  pthread_mutex_lock(&write_mutex);
  uint32_t request_id = next_request_id++;
  message[id_offset] = (unsigned char)(request_id >> 24);
  message[id_offset + 1] = (unsigned char)(request_id >> 16);
  message[id_offset + 2] = (unsigned char)(request_id >> 8);
  message[id_offset + 3] = (unsigned char)request_id;
  if (nvim_stdin >= 0 && ui_attached) {
    (void)write_all(nvim_stdin, message, p);
  }
  pthread_mutex_unlock(&write_mutex);
}

JNIEXPORT void JNICALL
Java_com_soulz3r_nvim_MainActivity_nativeStop(JNIEnv *env, jobject activity) {
  (void)env;
  (void)activity;
  stop_nvim();
}
