-- Run inside the embedded Neovim UI with:
-- :luafile /path/to/tests/runtime-child-env.lua
--
-- This verifies that Neovim child processes inherit the environment created by
-- RuntimeManager, including the execution compatibility variables.

local keys = {
  "PREFIX",
  "HOME",
  "TMPDIR",
  "PATH",
  "SHELL",
  "TERMUX_APP__DATA_DIR",
  "TERMUX_APP__LEGACY_DATA_DIR",
  "LD_PRELOAD",
  "LD_LIBRARY_PATH",
}

local shell = vim.env.SHELL
assert(type(shell) == "string" and shell ~= "", "SHELL is not configured")

local format = {}
for _, key in ipairs(keys) do
  format[#format + 1] = string.format('printf "%%s\\n" "$%s"', key)
end

format[#format + 1] = "printf '__NVIM_ENV_END__'"

local result = vim.system({ shell, "-c", table.concat(format, "; ") }, {
  text = true,
}):wait()

assert(result.code == 0, "Child shell failed: " .. (result.stderr or "unknown error"))

local values = vim.split(result.stdout or "", "\n", { plain = true })
assert(values[#values] == "__NVIM_ENV_END__", "Child process output was incomplete")
table.remove(values)
assert(#values == #keys, "Child process returned an unexpected environment record count")

for index, key in ipairs(keys) do
  local expected = vim.env[key] or ""
  local actual = values[index] or ""
  assert(actual == expected,
    string.format("%s did not propagate: parent=%q child=%q", key, expected, actual))
end

print("Runtime child-process environment: all checks passed")
