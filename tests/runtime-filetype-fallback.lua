-- Run inside the embedded Neovim UI with:
-- :luafile /path/to/nvim-android/tests/runtime-filetype-fallback.lua
--
-- The APK does not bundle Tree-sitter grammar binaries. These built-in
-- filetype plugins must still load cleanly when their parser is unavailable.

local api = vim.api
local original_buf = api.nvim_get_current_buf()
local test_buf = api.nvim_create_buf(false, true)

api.nvim_set_current_buf(test_buf)

for _, filetype in ipairs({ "lua", "query", "markdown", "help" }) do
  vim.bo[test_buf].filetype = ""
  vim.bo[test_buf].filetype = filetype
  assert(
    vim.bo[test_buf].filetype == filetype,
    ("FileType did not remain %q"):format(filetype)
  )
end

api.nvim_set_current_buf(original_buf)
api.nvim_buf_delete(test_buf, { force = true })

print("Filetype parser fallback: all checks passed")
