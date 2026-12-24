#define _POSIX_C_SOURCE 200809L
#include "runtime_env.h"
#include <errno.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
extern char **environ;

static const char *key_end(const char *entry) {
  return entry != NULL ? strchr(entry, '=') : NULL;
}

static int valid_key(const char *entry, size_t length) {
  if (entry == NULL || length == 0U) return 0;
  unsigned char first = (unsigned char)entry[0];
  if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z')
        || first == '_')) return 0;
  for (size_t i = 1; i < length; ++i) {
    unsigned char c = (unsigned char)entry[i];
    if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
          || (c >= '0' && c <= '9') || c == '_')) return 0;
  }
  return 1;
}

static int same_key(const char *left, const char *right) {
  const char *le = key_end(left), *re = key_end(right);
  if (le == NULL || re == NULL) return 0;
  size_t ll = (size_t)(le - left), rl = (size_t)(re - right);
  return ll == rl && memcmp(left, right, ll) == 0;
}

void runtime_env_free(char **environment) {
  if (environment == NULL) return;
  for (size_t i = 0; environment[i] != NULL; ++i) free(environment[i]);
  free(environment);
}

char **runtime_env_build(const char *const *overrides, size_t override_count) {
  if (override_count > 0U && overrides == NULL) {
    errno = EINVAL;
    return NULL;
  }
  for (size_t i = 0; i < override_count; ++i) {
    const char *end = key_end(overrides[i]);
    if (end == NULL || !valid_key(overrides[i], (size_t)(end - overrides[i]))) {
      errno = EINVAL;
      return NULL;
    }
    for (size_t j = 0; j < i; ++j) {
      if (same_key(overrides[i], overrides[j])) {
        errno = EINVAL;
        return NULL;
      }
    }
  }

  size_t source_count = 0;
  while (environ != NULL && environ[source_count] != NULL) ++source_count;
  if (override_count == SIZE_MAX
      || source_count > SIZE_MAX - override_count - 1U) {
    errno = ENOMEM;
    return NULL;
  }
  char **result = calloc(source_count + override_count + 1U, sizeof(*result));
  if (result == NULL) {
    errno = ENOMEM;
    return NULL;
  }

  size_t destination = 0;
  for (size_t i = 0; i < source_count; ++i) {
    int replaced = 0;
    for (size_t j = 0; j < override_count; ++j) {
      if (same_key(environ[i], overrides[j])) {
        replaced = 1;
        break;
      }
    }
    if (replaced) continue;
    result[destination] = strdup(environ[i]);
    if (result[destination] == NULL) {
      runtime_env_free(result);
      errno = ENOMEM;
      return NULL;
    }
    ++destination;
  }
  for (size_t i = 0; i < override_count; ++i) {
    result[destination] = strdup(overrides[i]);
    if (result[destination] == NULL) {
      runtime_env_free(result);
      errno = ENOMEM;
      return NULL;
    }
    ++destination;
  }
  result[destination] = NULL;
  return result;
}
