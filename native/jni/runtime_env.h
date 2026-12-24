#ifndef NVIM_ANDROID_RUNTIME_ENV_H
#define NVIM_ANDROID_RUNTIME_ENV_H
#include <stddef.h>
char **runtime_env_build(const char *const *overrides, size_t override_count);
void runtime_env_free(char **environment);
#endif
