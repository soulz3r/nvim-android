local directory = vim.env.NVIM_ANDROID_CLIPBOARD_DIR
if not directory or directory == "" then
  return
end

local input_path = directory .. "/clipboard-in.json"
local output_path = directory .. "/clipboard-out.json"

local function read_clipboard()
  local file = io.open(input_path, "rb")
  if not file then
    return {}, "v"
  end

  local contents = file:read("*a")
  file:close()

  local ok, value = pcall(vim.json.decode, contents)
  if not ok or type(value) ~= "table" or type(value.lines) ~= "table" then
    return {}, "v"
  end

  return value.lines, value.regtype or "v"
end

local function write_clipboard(lines, regtype)
  local temporary = output_path .. ".tmp"
  local file, err = io.open(temporary, "wb")
  if not file then
    error("nvim-android clipboard: " .. tostring(err))
  end

  local ok, encoded = pcall(vim.json.encode, {
    lines = lines,
    regtype = regtype,
  })
  if not ok then
    file:close()
    os.remove(temporary)
    error("nvim-android clipboard: could not encode clipboard data")
  end

  file:write(encoded)
  file:close()
  local renamed, rename_error = os.rename(temporary, output_path)
  if not renamed then
    os.remove(temporary)
    error("nvim-android clipboard: " .. tostring(rename_error))
  end
end

local function copy(lines, regtype)
  write_clipboard(lines, regtype)
end

local function paste()
  return read_clipboard()
end

vim.g.clipboard = {
  name = "Android Clipboard",
  copy = {
    ["+"] = copy,
    ["*"] = copy,
  },
  paste = {
    ["+"] = paste,
    ["*"] = paste,
  },
  cache_enabled = 0,
}

vim.opt.clipboard:append("unnamedplus")
