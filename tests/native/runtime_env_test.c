#define _POSIX_C_SOURCE 200809L
#include "runtime_env.h"
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static const char *find_entry(char *const *env, const char *key) {
  size_t n = strlen(key);
  for (size_t i = 0; env[i] != NULL; ++i)
    if (strncmp(env[i], key, n) == 0 && env[i][n] == '=') return env[i];
  return NULL;
}

int main(void) {
  assert(setenv("RUNTIME_ENV_TEST_KEEP", "preserved", 1) == 0);
  assert(setenv("RUNTIME_ENV_TEST_OVERRIDE", "inherited", 1) == 0);
  assert(setenv("RUNTIME_ENV_TEST_CLEAR", "must-not-leak", 1) == 0);
  const char *overrides[] = {
    "RUNTIME_ENV_TEST_OVERRIDE=manager",
    "RUNTIME_ENV_TEST_CLEAR=",
    "RUNTIME_ENV_TEST_NEW=value=with=equals"
  };
  char **env = runtime_env_build(overrides, 3U);
  assert(env != NULL);
  const char *entry = find_entry(env, "RUNTIME_ENV_TEST_KEEP");
  assert(entry != NULL && strcmp(entry, "RUNTIME_ENV_TEST_KEEP=preserved") == 0);
  entry = find_entry(env, "RUNTIME_ENV_TEST_OVERRIDE");
  assert(entry != NULL && strcmp(entry, "RUNTIME_ENV_TEST_OVERRIDE=manager") == 0);
  entry = find_entry(env, "RUNTIME_ENV_TEST_CLEAR");
  assert(entry != NULL && strcmp(entry, "RUNTIME_ENV_TEST_CLEAR=") == 0);
  entry = find_entry(env, "RUNTIME_ENV_TEST_NEW");
  assert(entry != NULL && strcmp(entry, "RUNTIME_ENV_TEST_NEW=value=with=equals") == 0);
  size_t matches = 0;
  for (size_t i = 0; env[i] != NULL; ++i)
    if (strncmp(env[i], "RUNTIME_ENV_TEST_OVERRIDE=", 26U) == 0) ++matches;
  assert(matches == 1U);
  runtime_env_free(env);

  const char *invalid[] = {"=empty-key"};
  errno = 0;
  assert(runtime_env_build(invalid, 1U) == NULL && errno == EINVAL);
  const char *duplicate[] = {"DUPLICATE=value", "DUPLICATE=again"};
  errno = 0;
  assert(runtime_env_build(duplicate, 2U) == NULL && errno == EINVAL);
  assert(unsetenv("RUNTIME_ENV_TEST_KEEP") == 0);
  assert(unsetenv("RUNTIME_ENV_TEST_OVERRIDE") == 0);
  assert(unsetenv("RUNTIME_ENV_TEST_CLEAR") == 0);
  puts("runtime_env: all tests passed");
  return 0;
}
