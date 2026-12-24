package com.soulz3r.nvim;

import android.content.Context;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

public final class RuntimeManager {
    private static final Object PROCESS_LOCK = new Object();
    private static final String DEFAULT_ID="system-001";
    private static final String DEFAULT_NAME="Default";
    private static final int SCHEMA_VERSION=1;
    private static final int MAX_NAME_LENGTH=48;
    private final File systemsDir;
    private final File activeFile;
    private final File lockFile;
    private final File legacyHome;
    private final String applicationDataDirectory;
    private final String legacyApplicationDataDirectory;

    public RuntimeManager(Context context) {
        this(getAppFilesDirectory(context),
                getApplicationDataDirectory(context),
                getLegacyApplicationDataDirectory(context));
    }

    RuntimeManager(File files) {
        this(files,
                files == null || files.getParentFile() == null
                        ? null : files.getParentFile().getAbsolutePath(),
                null);
    }

    RuntimeManager(File files, String applicationDataDirectory,
                   String legacyApplicationDataDirectory) {
        if (files == null || !files.isAbsolute()) {
            throw new IllegalArgumentException("App files directory must be absolute");
        }
        requireAbsoluteDirectory(applicationDataDirectory, "Application data directory");
        if (legacyApplicationDataDirectory != null
                && !legacyApplicationDataDirectory.isEmpty()) {
            requireAbsoluteDirectory(legacyApplicationDataDirectory,
                    "Legacy application data directory");
        }
        this.applicationDataDirectory = applicationDataDirectory;
        this.legacyApplicationDataDirectory = legacyApplicationDataDirectory;
        systemsDir=new File(files,"systems");
        activeFile=new File(systemsDir,"active-system");
        lockFile=new File(systemsDir,".runtime-manager.lock");
        legacyHome=new File(files,"home");
    }

    private static Context getApplicationContext(Context context) {
        if (context == null) throw new IllegalArgumentException("Context must not be null");
        Context app=context.getApplicationContext();
        return app != null ? app : context;
    }

    private static File getAppFilesDirectory(Context context) {
        File files=getApplicationContext(context).getFilesDir();
        if (files == null) throw new IllegalArgumentException("App files directory is unavailable");
        return files;
    }

    private static String getApplicationDataDirectory(Context context) {
        Context app=getApplicationContext(context);
        String dataDirectory=app.getApplicationInfo().dataDir;
        if (dataDirectory == null || dataDirectory.isEmpty()) {
            throw new IllegalArgumentException("Application data directory is unavailable");
        }
        return dataDirectory;
    }

    private static String getLegacyApplicationDataDirectory(Context context) {
        Context app=getApplicationContext(context);
        File legacy=new File("/data/data/" + app.getPackageName());
        return legacy.isDirectory() ? legacy.getAbsolutePath() : null;
    }

    private static void requireAbsoluteDirectory(String path, String label) {
        if (path == null || path.isEmpty() || !new File(path).isAbsolute()) {
            throw new IllegalArgumentException(label + " must be an absolute path");
        }
    }

    public synchronized SystemEnvironment prepareActiveSystem() throws IOException {
        return prepareActiveSystem(DEFAULT_NAME);
    }

    public synchronized SystemEnvironment prepareActiveSystem(String initialDisplayName)
            throws IOException {
        String displayName=validateDisplayName(initialDisplayName);
        synchronized (PROCESS_LOCK) {
            ensureDir(systemsDir);
            try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                    lockFile.toPath(), java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE);
                 java.nio.channels.FileLock ignored = channel.lock()) {
                String id=readActiveId();
                if (id==null) {
                    ensureSystem(DEFAULT_ID,displayName,true);
                    writeAtomic(activeFile,DEFAULT_ID+"\n");
                    id=DEFAULT_ID;
                } else {
                    ensureExistingSystem(id);
                }
                return environment(id);
            }
        }
    }

    private void ensureExistingSystem(String id) throws IOException {
        validateId(id);
        File root=new File(systemsDir,id);
        File prefix=new File(root,"usr");
        File home=new File(root,"home");
        File metadataDirectory=new File(root,"metadata");
        File metadata=metadataFile(id);
        if (!root.isDirectory() || !prefix.isDirectory() || !home.isDirectory()
                || !metadataDirectory.isDirectory() || !metadata.isFile()) {
            throw new IOException("Active system is incomplete; refusing to recreate it: "+id);
        }
        readMetadata(metadata,id);
        for (String child:new String[]{"bin","etc","include","lib","libexec","share","var"}) {
            if (!new File(prefix,child).isDirectory()) {
                throw new IOException("Active system prefix is incomplete: "+id+"/"+child);
            }
        }
        ensureDir(new File(root,"tmp"));
        for (String child:new String[]{".config",".local/share",".local/state",".cache"}) {
            ensureDir(new File(home,child));
        }
    }

    private void ensureSystem(String id,String displayName,boolean migrateLegacy)
            throws IOException {
        validateId(id);
        File root=new File(systemsDir,id);
        ensureDir(root);
        File prefix=new File(root,"usr");
        File home=new File(root,"home");
        File tmp=new File(root,"tmp");
        File metadataDir=new File(root,"metadata");
        ensureDir(prefix);
        for (String child:new String[]{"bin","etc","include","lib","libexec","share","var"}) {
            ensureDir(new File(prefix,child));
        }
        ensureDir(tmp);
        ensureDir(metadataDir);
        if (migrateLegacy && legacyHome.exists()) {
            if (home.exists()) {
                throw new IOException("Legacy and new HOME both exist; refusing to overwrite: "
                        +legacyHome+" and "+home);
            }
            try {
                Files.move(legacyHome.toPath(),home.toPath(),StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(legacyHome.toPath(),home.toPath());
            }
        }
        ensureDir(home);
        for (String child:new String[]{".config",".local/share",".local/state",".cache"}) {
            ensureDir(new File(home,child));
        }

        File metadataFile=new File(metadataDir,"system.json");
        if (!metadataFile.exists()) {
            JSONObject metadata=new JSONObject();
            try {
                long now=System.currentTimeMillis();
                metadata.put("schemaVersion",SCHEMA_VERSION);
                metadata.put("id",id);
                metadata.put("displayName",validateDisplayName(displayName));
                metadata.put("createdAt",now);
                metadata.put("updatedAt",now);
            } catch (JSONException error) {
                throw new IOException("Could not create system metadata",error);
            }
            writeAtomic(metadataFile,metadata.toString()+"\n");
        } else {
            readMetadata(metadataFile,id);
        }
    }

    private SystemEnvironment environment(String id) throws IOException {
        JSONObject metadata=readMetadata(metadataFile(id),id);
        return environment(id,validateDisplayName(metadata.optString("displayName","")));
    }

    private SystemEnvironment environment(String id,String name) throws IOException {
        File root=new File(systemsDir,id);
        File prefix=new File(root,"usr");
        File home=new File(root,"home");
        File tmp=new File(root,"tmp");
        if (!root.isDirectory() || !prefix.isDirectory()
                || !home.isDirectory() || !tmp.isDirectory()) {
            throw new IOException("System filesystem is incomplete: "+id);
        }
        return new SystemEnvironment(id,name,root,prefix,home,tmp,
                applicationDataDirectory,legacyApplicationDataDirectory);
    }

    private JSONObject readMetadata(File file,String expectedId) throws IOException {
        byte[] bytes;
        try (InputStream in=new FileInputStream(file);
             ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[4096];
            int count;
            while ((count=in.read(buffer))!=-1) {
                if (out.size()+count>16384) throw new IOException("Metadata too large: "+file);
                out.write(buffer,0,count);
            }
            bytes=out.toByteArray();
        }
        try {
            JSONObject value=new JSONObject(new String(bytes,StandardCharsets.UTF_8));
            if (value.getInt("schemaVersion")!=SCHEMA_VERSION
                    || !expectedId.equals(value.getString("id"))) {
                throw new IOException("Unsupported or mismatched metadata: "+file);
            }
            validateDisplayName(value.getString("displayName"));
            long createdAt=value.getLong("createdAt");
            long updatedAt=value.getLong("updatedAt");
            if (createdAt<=0L || updatedAt<createdAt) {
                throw new IOException("Invalid metadata timestamps: "+file);
            }
            return value;
        } catch (JSONException error) {
            throw new IOException("Invalid system metadata: "+file,error);
        }
    }

    private File metadataFile(String id) throws IOException {
        validateId(id);
        return new File(new File(new File(systemsDir,id),"metadata"),"system.json");
    }

    private String readActiveId() throws IOException {
        if (!activeFile.exists()) return null;
        if (!activeFile.isFile()) {
            throw new IOException("Active system pointer is not a regular file: "+activeFile);
        }
        try (InputStream in=new FileInputStream(activeFile);
             ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[128];
            int count;
            while ((count=in.read(buffer))!=-1) {
                if (out.size()+count>128) throw new IOException("Active system ID too large");
                out.write(buffer,0,count);
            }
            String id=new String(out.toByteArray(),StandardCharsets.UTF_8).trim();
            validateId(id);
            return id;
        }
    }

    public static String validateDisplayName(String input) throws IOException {
        if (input==null) throw new IOException("System name must not be empty");
        String name=input.trim();
        if (name.isEmpty() || name.length()>MAX_NAME_LENGTH) {
            throw new IOException("System name must contain 1 to "+MAX_NAME_LENGTH+" characters");
        }
        for (int i=0;i<name.length();i++) {
            char c=name.charAt(i);
            if (Character.isISOControl(c) || c=='/' || c=='\\') {
                throw new IOException("System name contains an invalid character");
            }
        }
        return name;
    }

    private static void validateId(String id) throws IOException {
        if (!isValidId(id)) throw new IOException("Invalid system ID");
    }

    private static boolean isValidId(String id) {
        return id!=null && id.matches("[a-z0-9][a-z0-9-]{0,63}");
    }

    private static void ensureDir(File dir) throws IOException {
        if (dir.isDirectory()) return;
        if (dir.exists() || !dir.mkdirs()) throw new IOException("Could not create directory: "+dir);
    }

    private static void writeAtomic(File destination,String value) throws IOException {
        File parent=destination.getParentFile();
        if (parent==null) throw new IOException("Destination has no parent: "+destination);
        ensureDir(parent);
        File temporary=new File(parent,destination.getName()+".tmp");
        try (FileOutputStream out=new FileOutputStream(temporary)) {
            out.write(value.getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        try {
            try {
                Files.move(temporary.toPath(),destination.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(temporary.toPath(),destination.toPath(),
                        StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException failure) {
            if (temporary.exists() && !temporary.delete()) {
                failure.addSuppressed(new IOException("Could not remove "+temporary));
            }
            throw failure;
        }
    }

    public static final class SystemEnvironment {
        public String[] buildProcessEnvironment(String runtimePath, String clipboardPath)
                throws IOException {
            requireAbsolutePath(runtimePath, "VIMRUNTIME");
            requireAbsolutePath(clipboardPath, "NVIM_ANDROID_CLIPBOARD_DIR");
            Map<String,String> values = new LinkedHashMap<>();
            String prefix = prefixDirectory.getAbsolutePath();
            String home = homeDirectory.getAbsolutePath();
            String temporary = temporaryDirectory.getAbsolutePath();
            File prefixBin = new File(prefixDirectory, "bin");
            File bash = new File(prefixBin, "bash");
            File termuxExec = new File(prefixDirectory, "lib/libtermux-exec-ld-preload.so");
            values.put("VIMRUNTIME", runtimePath);
            values.put("PREFIX", prefix);
            values.put("HOME", home);
            values.put("PWD", home);
            values.put("PATH", prefixBin.getAbsolutePath());
            values.put("SHELL", bash.isFile() ? bash.getAbsolutePath() : "/system/bin/sh");
            values.put("TMPDIR", temporary);
            values.put("TMP", temporary);
            values.put("TEMP", temporary);
            values.put("XDG_CONFIG_HOME", new File(homeDirectory, ".config").getAbsolutePath());
            values.put("XDG_DATA_HOME", new File(homeDirectory, ".local/share").getAbsolutePath());
            values.put("XDG_STATE_HOME", new File(homeDirectory, ".local/state").getAbsolutePath());
            values.put("XDG_CACHE_HOME", new File(homeDirectory, ".cache").getAbsolutePath());
            values.put("NVIM_ANDROID_CLIPBOARD_DIR", clipboardPath);
            values.put("TERMUX_APP__DATA_DIR", applicationDataDirectory);
            if (legacyApplicationDataDirectory != null
                    && !legacyApplicationDataDirectory.isEmpty()) {
                values.put("TERMUX_APP__LEGACY_DATA_DIR",
                        legacyApplicationDataDirectory);
            }
            values.put("LD_LIBRARY_PATH", "");
            values.put("LD_PRELOAD", termuxExec.isFile() ? termuxExec.getAbsolutePath() : "");
            String[] entries = new String[values.size()];
            int index = 0;
            for (Map.Entry<String,String> entry : values.entrySet()) {
                entries[index++] = entry.getKey() + "=" + entry.getValue();
            }
            return entries;
        }

        private static void requireAbsolutePath(String path, String key) throws IOException {
            if (path == null || path.isEmpty() || !new File(path).isAbsolute()) {
                throw new IOException(key + " must be an absolute path");
            }
        }

        public final String id;
        public final String displayName;
        public final File systemDirectory;
        public final File prefixDirectory;
        public final File homeDirectory;
        public final File temporaryDirectory;
        public final String applicationDataDirectory;
        public final String legacyApplicationDataDirectory;

        private SystemEnvironment(String id,String name,File root,File prefix,File home,File tmp,
                                  String applicationDataDirectory,
                                  String legacyApplicationDataDirectory) {
            this.id=id;
            this.displayName=name;
            this.systemDirectory=root;
            this.prefixDirectory=prefix;
            this.homeDirectory=home;
            this.temporaryDirectory=tmp;
            this.applicationDataDirectory=applicationDataDirectory;
            this.legacyApplicationDataDirectory=legacyApplicationDataDirectory;
        }
    }
}
