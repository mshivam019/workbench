package dev.pocket.workbench;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.system.Os;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** Workbench's private Linux environment. Never reads another app's sandbox. */
final class AppRuntime {
    static final String DISTRO="workbench";
    private final Context context;
    final File prefix, home, rootfs;
    AppRuntime(Context context) {
        this.context=context.getApplicationContext();
        prefix=new File(context.getFilesDir(),"runtime/usr");
        home=new File(context.getFilesDir(),"runtime/home");
        rootfs=new File(prefix,"var/lib/pr/containers/"+DISTRO+"/rootfs");
    }
    boolean ready(){return new File(rootfs,"root/.workbench-ready").isFile();}
    boolean installed(){return new File(rootfs,"etc/passwd").isFile();}
    File nativeFile(String name){return new File(context.getApplicationInfo().nativeLibraryDir,name);}
    void prepare() throws Exception {
        for(File dir:new File[]{prefix,home,new File(prefix,"bin"),new File(prefix,"tmp"),new File(prefix,"etc/pr"),new File(prefix,"var/lib/pr/dlcache")}) {
            if(!dir.isDirectory()&&!dir.mkdirs())throw new IOException("Cannot create private runtime directories");
        }
        for(String[] pair:new String[][]{{"busybox","libbusybox.so"},{"proot","libproot.so"},{"pr-cli","libpr-cli.so"}}) {
            File link=new File(prefix,"bin/"+pair[0]);
            String target=nativeFile(pair[1]).getAbsolutePath();
            if(!Files.isSymbolicLink(link.toPath())||!Files.readSymbolicLink(link.toPath()).toString().equals(target)){
                Files.deleteIfExists(link.toPath());
                Os.symlink(target,link.getAbsolutePath());
            }
        }
        if(installed()) {
            File links=new File(rootfs,".l2s");
            if(!links.isDirectory()&&!links.mkdir())throw new IOException("Cannot create runtime hard-link storage");
            long version=context.getPackageManager().getPackageInfo(context.getPackageName(),0).lastUpdateTime;
            File marker=new File(rootfs,"root/.workbench-assets");
            String current=Long.toString(version);
            if(!marker.isFile()||!new String(Files.readAllBytes(marker.toPath()),StandardCharsets.UTF_8).equals(current)){
                copyAsset("workspace.py",new File(rootfs,"root/.local/share/workbench/workspace.py"));
                copyAsset("chat.py",new File(rootfs,"root/.local/share/workbench/chat.py"));
                copyAsset("tools.py",new File(rootfs,"root/.local/share/workbench/tools.py"));
                copyAsset("tailscale.py",new File(rootfs,"root/.local/share/workbench/tailscale.py"));
                copyAsset("ssh.py",new File(rootfs,"root/.local/share/workbench/ssh.py"));
                for(String name:new String[]{"providers.py","occ-provider.mjs","opencode_runtime.py","opencode_provider.py","opencode_chat.py","codex_runtime.py","claude_runtime.py","gemini_provider.py","chat_terminal.py","session_sync.py","cli_sessions.py","antigravity_sessions.py","chat_attachments.py","omp_worker.py","agy_worker.py","devtools.py","checkpoints.py","packages.py","storage.py"})
                    copyAsset(name,new File(rootfs,"root/.local/share/workbench/"+name));
                for(String name:new String[]{"package.json","pnpm-lock.yaml","toolchain.mjs","toolchain.json","install_bun.py","smoke-lsp.mjs","smoke-bun.mjs"})
                    copyAsset("tooling/"+name,new File(rootfs,"root/.local/share/workbench/tooling/"+name));
                Files.write(marker.toPath(),current.getBytes(StandardCharsets.UTF_8));
            }
        }
    }
    private void copyAsset(String name,File dest)throws IOException {
        if(!dest.getParentFile().isDirectory()&&!dest.getParentFile().mkdirs())throw new IOException("Cannot create runtime support directory");
        try(InputStream input=context.getAssets().open(name);OutputStream output=new FileOutputStream(dest)){byte[] buffer=new byte[8192];int count;while((count=input.read(buffer))!=-1)output.write(buffer,0,count);}
    }
    Map<String,String> environment() {
        Map<String,String> env=new HashMap<>(System.getenv());
        env.put("APP_PREFIX",prefix.getAbsolutePath());env.put("APP_HOME",home.getAbsolutePath());env.put("APP_PACKAGE",context.getPackageName());
        env.put("HOME",home.getAbsolutePath());env.put("PATH",new File(prefix,"bin")+":/system/bin");
        env.put("PROOT_TMP_DIR",context.getCacheDir().getAbsolutePath());env.put("TMPDIR",context.getCacheDir().getAbsolutePath());
        env.put("PROOT_LOADER",nativeFile("libproot-loader.so").getAbsolutePath());env.put("PROOT_NO_SECCOMP","1");
        env.put("TERM","xterm-256color");env.put("COLORTERM","truecolor");
        ConnectivityManager manager=context.getSystemService(ConnectivityManager.class);
        LinkProperties props=manager.getLinkProperties(manager.getActiveNetwork());
        if(props!=null){List<String> servers=new ArrayList<>();for(java.net.InetAddress address:props.getDnsServers())servers.add(address.getHostAddress());env.put("APP_DNS_SERVERS",String.join(",",servers));}
        return env;
    }
    ProcessBuilder nativeCommand(String...args) {
        List<String> command=new ArrayList<>();command.add(nativeFile("libpr-cli.so").getAbsolutePath());Collections.addAll(command,args);
        ProcessBuilder builder=new ProcessBuilder(command).directory(home);
        builder.environment().clear();builder.environment().putAll(environment());return builder;
    }
    String[] shellArguments(String directory,String command) {
        // pr-cli joins trailing arguments into a shell command; pass one fully quoted command.
        List<String> args=new ArrayList<>(Arrays.asList(nativeFile("libpr-cli.so").getAbsolutePath(),"login",DISTRO,"--isolated"));
        // Emulated hard links contain absolute host paths. Bind only our own sandbox and its alias.
        String data=context.getApplicationInfo().dataDir;
        args.add("--custom-bind");args.add(data+":"+data);
        File alias=new File("/data/data/"+context.getPackageName());
        if(alias.isDirectory()&&!alias.getAbsolutePath().equals(data)){args.add("--custom-bind");args.add(alias+":"+alias);}
        args.add("--");args.add("exec /bin/bash -c "+MainActivity.quote("export PATH=/root/.local/bin:/root/.bun/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin\nexport LC_ALL=C.UTF-8\ncd -- "+MainActivity.quote(directory)+" || exit\n"+command));
        return args.toArray(new String[0]);
    }
    ProcessBuilder shell(String directory,String command) {
        ProcessBuilder builder=new ProcessBuilder(shellArguments(directory,command)).directory(home);
        builder.environment().clear();builder.environment().putAll(environment());return builder;
    }
    String[] nativeEnvironment() {
        List<String> pairs=new ArrayList<>();environment().forEach((key,value)->{pairs.add(key);pairs.add(value);});return pairs.toArray(new String[0]);
    }
    static final String BASE_INSTALL="set -eu\nexport DEBIAN_FRONTEND=noninteractive\nprintf '#!/bin/sh\\nexit 101\\n' > /usr/sbin/policy-rc.d\nchmod 755 /usr/sbin/policy-rc.d\napt-get update\napt-get -f install -y\napt-get install -y --no-install-recommends ca-certificates curl git python3 openssl openssh-client openssh-server procps\nmkdir -p /root/GitHub /root/.local/bin /root/.local/share/workbench /run/sshd\nchmod 700 /root\nssh-keygen -A\nprintf 'export PATH=\"$HOME/.local/bin:$HOME/.bun/bin:$PATH\"\\n' > /etc/profile.d/workbench.sh\napt-get clean\npython3 -c 'import os,platform; print(\"WORKBENCH_RUNTIME_READY\",platform.machine(),os.getuid())'\ngit --version\nssh -V\ntouch /root/.workbench-ready\n";
}
