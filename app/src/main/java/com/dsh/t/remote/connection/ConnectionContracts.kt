/*
 * DSH T-remote: host-scoped connection contracts.
 * Copyright 2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.dsh.t.remote.connection


import com.dsh.t.remote.model.DshSessionRef
import com.dsh.t.remote.model.DshWorkspaceRef
import com.dsh.t.remote.model.HostId
import java.nio.charset.StandardCharsets
import java.util.Base64

private const val LOOPBACK_HOST = "127.0.0.1"
private val TMUX_SESSION_NAME = Regex("^[A-Za-z0-9._-]{1,64}$")

/** A DSH endpoint that can only point at one host's remote loopback listener. */
data class DshLoopbackTarget(
    val hostId: HostId,
    val port: Int,
) {
    val host: String = LOOPBACK_HOST

    init {
        require(port in 1..65535) { "dshPort must be between 1 and 65535" }
    }

    /** The URL authority used by HTTP, SSE, and WebSocket consumers. */
    val authority: String
        get() = "$host:$port"
}

/** Immutable request passed to an SSH local-forward implementation. */
data class LocalForwardRequest(
    val target: DshLoopbackTarget,
    val preferredLocalPort: Int? = null,
) {
    init {
        preferredLocalPort?.let { require(it in 1024..65535) { "local port must be between 1024 and 65535" } }
    }
}

/**
 * A single SSH local-forward lease. The implementation must forward only [remoteTarget].
 * Closing the lease closes the tunnel but deliberately does not stop the remote DSH service.
 */
interface SshLocalForwardLease : AutoCloseable {
    val hostId: HostId
    val remoteTarget: DshLoopbackTarget
    val localPort: Int

    /** Local HTTP/SSE/WebSocket consumers always use the loopback side of the tunnel. */
    val localAuthority: String
        get() = "$LOOPBACK_HOST:$localPort"

    override fun close()
}

/** Small adapter for a platform SSH forward with an idempotent close callback. */
class CallbackSshLocalForwardLease(
    override val hostId: HostId,
    override val remoteTarget: DshLoopbackTarget,
    override val localPort: Int,
    private val closeCallback: () -> Unit,
) : SshLocalForwardLease {
    private var closed = false

    init {
        require(localPort in 1024..65535) { "local port must be between 1024 and 65535" }
    }

    @Synchronized
    override fun close() {
        if (!closed) {
            closed = true
            closeCallback()
        }
    }
}

/** Injection seam for the existing SSH implementation or a fake in JVM tests. */
fun interface SshLocalForwardFactory {
    suspend fun open(request: LocalForwardRequest): SshLocalForwardLease
}

/** A connection's event stream is independently cancellable from the SSH tunnel. */
fun interface HostEventSubscription : AutoCloseable {
    override fun close()
}

/** A protocol-aware remote platform used for terminal restore policy. */
enum class RemotePlatform {
    LINUX,
    DARWIN,
    WINDOWS,
}

/** Only fixed restore policies are exposed; callers cannot inject arbitrary shell text. */
sealed interface TerminalRestoreStrategy {
    data object PlainShell : TerminalRestoreStrategy

    data class Tmux(
        val sessionName: String,
    ) : TerminalRestoreStrategy {
        init {
            require(sessionName.matches(TMUX_SESSION_NAME)) {
                "tmux session name must contain only ASCII letters, digits, '.', '_' or '-'"
            }
        }
    }
}

/** The only supported remote DSH launch strategies. */
enum class RemoteLaunchStrategy {
    NONE,
    DSH_HEADLESS,
}

/** Host-scoped settings needed by the connection coordinator. */
data class HostConnectionConfig(
    val hostId: HostId,
    val dshPort: Int = 3080,
    val launchStrategy: RemoteLaunchStrategy = RemoteLaunchStrategy.DSH_HEADLESS,
    val terminalRestore: TerminalRestoreStrategy = TerminalRestoreStrategy.PlainShell,
    val platform: RemotePlatform = RemotePlatform.LINUX,
    val preferredLocalPort: Int? = null,
) {
    val target: DshLoopbackTarget = DshLoopbackTarget(hostId, dshPort)

    init {
        preferredLocalPort?.let { require(it in 1024..65535) { "local port must be between 1024 and 65535" } }
        if (platform == RemotePlatform.WINDOWS && terminalRestore is TerminalRestoreStrategy.Tmux) {
            throw IllegalArgumentException("tmux restore is only supported on Linux or macOS")
        }
    }
}

/** A fixed command represented as argv, never as an interpolated shell command. */
data class FixedRemoteCommand(
    val argv: List<String>,
    val dshPort: Int? = null,
) {
    init {
        require(argv.isNotEmpty()) { "remote command must not be empty" }
        require(argv.all { it.isNotEmpty() }) { "remote command arguments must not be empty" }
        dshPort?.let { require(it in 1..65535) { "dshPort must be between 1 and 65535" } }
    }

    /** POSIX shell representation for SSH exec implementations that require one string. */
    fun asPosixShellCommand(): String = argv.joinToString(" ", transform = ::quotePosix)

    /** Shell-neutral representation for the fixed Node bootstrap used on Windows and POSIX. */
    fun asPortableShellCommand(): String = argv.joinToString(" ", transform = ::quotePortable)

    companion object {
        private val SAFE_UNQUOTED = Regex("^[A-Za-z0-9_./:-]+$")
        private val SAFE_DOUBLE_QUOTED = Regex("^[A-Za-z0-9_./:(),'=+\\-]+$")

        private fun quotePosix(value: String): String = if (SAFE_UNQUOTED.matches(value)) value else "'${value.replace("'", "'\\\"'\\\"'")}'"

        private fun quotePortable(value: String): String {
            if (SAFE_UNQUOTED.matches(value)) return value
            require(SAFE_DOUBLE_QUOTED.matches(value)) { "remote command argument is not portable-shell safe" }
            return "\"$value\""
        }
    }
}

/**
 * Builds the one permitted background DSH command. This intentionally returns argv, allowing an
 * SSH implementation to use an exec API without shell parsing or user-controlled fragments.
 */
object DshLaunchCommandBuilder {
    fun build(strategy: RemoteLaunchStrategy, port: Int): FixedRemoteCommand? {
        require(port in 1..65535) { "dshPort must be between 1 and 65535" }
        return when (strategy) {
            RemoteLaunchStrategy.NONE -> null

            RemoteLaunchStrategy.DSH_HEADLESS -> FixedRemoteCommand(
                listOf(
                    "node",
                    "-e",
                    encodedBootstrap(port),
                ),
                dshPort = port,
            )
        }
    }

    /**
     * Starts the public `dsh web --no-open` entry point. Windows uses a limited, interactive-user
     * scheduled task. Linux serializes launch decisions with flock, prefers an existing
     * dsh-web.service, and otherwise creates one fixed-name systemd user transient unit. No DSH
     * process is parented by the SSH exec session.
     */
    private fun encodedBootstrap(port: Int): String {
        val script = """
            (()=>{
              const cp=require('child_process'),fs=require('fs'),os=require('os'),path=require('path');
              const port=$port,home=os.homedir(),logDir=path.join(home,'.dsh','logs');
              const args=['web','--host','127.0.0.1','--port','$port','--no-open'];
              fs.mkdirSync(logDir,{recursive:true});
              const out=path.join(logDir,'web-'+port+'.stdout.log');
              const err=path.join(logDir,'web-'+port+'.stderr.log');
              if(process.platform==='win32'){
                const appData=process.env.APPDATA;
                if(!appData)throw new Error('APPDATA is unavailable');
                const runDir=path.join(home,'.dsh','run');
                const cmdPath=path.join(runDir,'web-'+port+'.cmd');
                const vbsPath=path.join(runDir,'web-'+port+'.hidden.vbs');
                const xmlPath=path.join(runDir,'web-'+port+'.task.xml');
                const task='DSH-T-remote-Web-v3-'+port;
                const legacyTask='DSH-T-remote-Web-v2-'+port;
                const originalTask='DSH-T-remote-Web-'+port;
                const q=value=>'"'+value.replaceAll('"','""')+'"';
                const vbs=value=>'"'+value.replaceAll('"','""')+'"';
                const xml=value=>value.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;');
                fs.mkdirSync(runDir,{recursive:true});
                if(!fs.existsSync(cmdPath)){
                  const cli=path.join(appData,'npm','node_modules','@deepseek-ai','dsh','lib','bin.js');
                  if(!fs.existsSync(cli))throw new Error('global dsh CLI was not found');
                  const content='@echo off\r\ncd /d '+q(home)+'\r\n'+q(process.execPath)+' '+q(cli)+' web --host 127.0.0.1 --port '+port+' --no-open 1>>'+q(out)+' 2>>'+q(err)+'\r\n';
                  try{fs.writeFileSync(cmdPath,content,{flag:'wx',mode:384});}
                  catch(error){if(error?.code!=='EEXIST')throw error;}
                }
                const hiddenCommand='cmd.exe /d /c '+q(cmdPath);
                const vbsScript='Set shell = CreateObject("WScript.Shell")\r\n'+
                  'shell.CurrentDirectory = '+vbs(home)+'\r\n'+
                  'shell.Run '+vbs(hiddenCommand)+', 0, False\r\n';
                fs.writeFileSync(vbsPath,'\uFEFF'+vbsScript,{encoding:'utf16le',mode:384});
                // OpenSSH commonly exposes USERDOMAIN=WORKGROUP, which is not a resolvable local
                // account domain. Task Scheduler resolves the current interactive username safely.
                const user=process.env.USERNAME||'';
                if(!user)throw new Error('Windows user identity is unavailable');
                const taskXml='<?xml version="1.0" encoding="UTF-16"?>'+
                  '<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">'+
                  '<Triggers><TimeTrigger><StartBoundary>2099-01-01T00:00:00</StartBoundary><Enabled>true</Enabled></TimeTrigger></Triggers>'+
                  '<Principals><Principal id="Author"><UserId>'+xml(user)+'</UserId><LogonType>InteractiveToken</LogonType><RunLevel>LeastPrivilege</RunLevel></Principal></Principals>'+
                  '<Settings><MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy><DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries><StopIfGoingOnBatteries>false</StopIfGoingOnBatteries><AllowHardTerminate>true</AllowHardTerminate><StartWhenAvailable>false</StartWhenAvailable><RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable><AllowStartOnDemand>true</AllowStartOnDemand><Enabled>true</Enabled><Hidden>false</Hidden><RunOnlyIfIdle>false</RunOnlyIfIdle><WakeToRun>false</WakeToRun><ExecutionTimeLimit>PT0S</ExecutionTimeLimit><Priority>7</Priority></Settings>'+
                  '<Actions Context="Author"><Exec><Command>wscript.exe</Command><Arguments>'+xml('//B //NoLogo '+q(vbsPath))+'</Arguments></Exec></Actions></Task>';
                fs.writeFileSync(xmlPath,'\uFEFF'+taskXml,{encoding:'utf16le',mode:384});
                let result=cp.spawnSync('schtasks.exe',['/Query','/TN',task],{windowsHide:true,encoding:'utf8'});
                if(result.status!==0){
                  result=cp.spawnSync('schtasks.exe',['/Create','/TN',task,'/XML',xmlPath],{windowsHide:true,encoding:'utf8'});
                  if(result.status!==0)throw new Error('Windows task creation failed');
                }
                result=cp.spawnSync('schtasks.exe',['/Run','/TN',task],{windowsHide:true,encoding:'utf8'});
                if(result.status!==0)throw new Error('Windows task start failed');
                cp.spawnSync('schtasks.exe',['/Delete','/TN',legacyTask,'/F'],{windowsHide:true,encoding:'utf8'});
                cp.spawnSync('schtasks.exe',['/Delete','/TN',originalTask,'/F'],{windowsHide:true,encoding:'utf8'});
                return;
              }
              if(process.platform!=='linux')throw new Error('automatic DSH launch requires a systemd user service on this platform');
              const runDir=path.join(home,'.dsh','run'),lockPath=path.join(runDir,'web-'+port+'.lock');
              fs.mkdirSync(runDir,{recursive:true});
              function launchUnderLock(port,home){
                const cp=require('child_process');
                const sleep=millis=>Atomics.wait(new Int32Array(new SharedArrayBuffer(4)),0,0,millis);
                const run=(command,argv,timeout=15000)=>cp.spawnSync(command,argv,{encoding:'utf8',timeout,windowsHide:true});
                const output=result=>((result.stderr||'')+' '+(result.stdout||'')).replace(/[\r\n]+/g,' ').trim();
                const fail=(code,message)=>{console.error(message);process.exit(code);};
                const show=unit=>{
                  const result=run('systemctl',['--user','show',unit,'--no-pager','--property=LoadState','--property=ActiveState','--property=SubState','--property=Result','--property=NRestarts','--property=MainPID']);
                  const values={};
                  for(const line of (result.stdout||'').split(/\r?\n/)){
                    const split=line.indexOf('=');
                    if(split>0)values[line.slice(0,split)]=line.slice(split+1);
                  }
                  return {result,load:values.LoadState||'',active:values.ActiveState||'',sub:values.SubState||'',serviceResult:values.Result||'',restarts:values.NRestarts||'',pid:values.MainPID||''};
                };
                const summary=state=>'LoadState='+state.load+' ActiveState='+state.active+' SubState='+state.sub+' Result='+state.serviceResult+' NRestarts='+state.restarts+' MainPID='+state.pid;
                const waitForDecision=unit=>{
                  let state=show(unit);
                  for(let attempt=0;attempt<50;attempt++){
                    if(state.active==='active'&&state.sub==='running')return state;
                    if(state.active==='failed'||state.sub==='failed'||state.sub==='auto-restart')return state;
                    sleep(100);
                    state=show(unit);
                  }
                  return state;
                };
                const hasAddressConflict=(unit,since)=>{
                  const journal=run('journalctl',['--user','-u',unit,'--since=@'+since,'--no-pager','-o','cat'],10000);
                  return /EADDRINUSE|address already in use/i.test(output(journal));
                };
                const startExisting=unit=>{
                  const since=(Date.now()/1000).toFixed(3);
                  const started=run('systemctl',['--user','start',unit]);
                  const state=waitForDecision(unit);
                  if(hasAddressConflict(unit,since))fail(73,'EADDRINUSE: '+unit+' could not bind the configured DSH port; '+summary(state));
                  if(started.status!==0)fail(74,'DSH_MANAGED_SERVICE_FAILED: systemctl start '+unit+' failed: '+output(started)+'; '+summary(state));
                  if(state.active!=='active'||state.sub!=='running')fail(74,'DSH_MANAGED_SERVICE_FAILED: '+unit+' did not become active: '+summary(state));
                  console.log('DSH_LAUNCH_MODE=existing-service '+summary(state));
                };
                const official='dsh-web.service',officialState=show(official);
                if(!officialState.load&&officialState.result.status!==0)fail(74,'DSH_MANAGED_SERVICE_FAILED: could not inspect '+official+': '+output(officialState.result));
                if(officialState.load&&officialState.load!=='not-found'){
                  startExisting(official);
                  return;
                }
                const unit='dsh-t-remote-web-'+port+'.service';
                let transientState=show(unit);
                if(transientState.active==='active'&&transientState.sub==='running'){
                  console.log('DSH_LAUNCH_MODE=existing-transient '+summary(transientState));
                  return;
                }
                if(transientState.load&&transientState.load!=='not-found'){
                  run('systemctl',['--user','stop',unit]);
                  run('systemctl',['--user','reset-failed',unit]);
                  for(let attempt=0;attempt<20&&show(unit).load!=='not-found';attempt++)sleep(100);
                }
                const located=run('sh',['-lc','command -v dsh']);
                const executable=(located.stdout||'').trim().split(/\r?\n/)[0]||'';
                if(located.status!==0||!executable)fail(127,'dsh: command not found');
                const since=(Date.now()/1000).toFixed(3);
                const started=run('systemd-run',['--user','--unit='+unit,'--collect','--property=Restart=on-failure','--property=RestartSec=3s','--property=WorkingDirectory='+home,executable,'web','--host','127.0.0.1','--port',String(port),'--no-open']);
                transientState=waitForDecision(unit);
                if(hasAddressConflict(unit,since))fail(73,'EADDRINUSE: '+unit+' could not bind the configured DSH port; '+summary(transientState));
                if(started.status!==0)fail(74,'DSH_MANAGED_SERVICE_FAILED: systemd-run failed: '+output(started)+'; '+summary(transientState));
                if(transientState.active!=='active'||transientState.sub!=='running')fail(74,'DSH_MANAGED_SERVICE_FAILED: '+unit+' did not become active: '+summary(transientState));
                console.log('DSH_LAUNCH_MODE=new-transient '+summary(transientState));
              }
              const invocation='('+launchUnderLock.toString()+')('+port+','+JSON.stringify(home)+')';
              const locked=cp.spawnSync('flock',['-E','75','-w','15',lockPath,process.execPath,'-e',invocation],{encoding:'utf8',timeout:45000,windowsHide:true});
              if(locked.stdout)process.stdout.write(locked.stdout);
              if(locked.stderr)process.stderr.write(locked.stderr);
              if(locked.error){console.error('remote DSH launch lock failed: '+locked.error.message);process.exitCode=1;return;}
              if(locked.status===75){console.error('remote DSH launch lock timed out');process.exitCode=75;return;}
              process.exitCode=locked.status===null?124:locked.status;
            })()
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_8))
        return "eval(Buffer.from('$encoded','base64').toString())"
    }
}

/**
 * Builds the read-only command used to obtain the authenticated DSH launch material.
 *
 * The server-owned helper remains at [BOOTSTRAP_RELATIVE_PATH]. A fixed Node wrapper resolves
 * the account home through Node's platform-aware homedir implementation (USERPROFILE on Windows,
 * HOME on POSIX) without asking the remote login shell to expand an untrusted fragment. It calls
 * the helper's readBootstrap export with only the numeric remote port and writes the resulting JSON
 * to stdout; no token or URL is passed as an argument or echoed by this command.
 */
object DshBootstrapReadCommandBuilder {
    fun build(port: Int): FixedRemoteCommand {
        require(port in 1..65535) { "dshPort must be between 1 and 65535" }
        val script = """
            (()=>{
              const path=require('node:path'),os=require('node:os');
              const helper=require(path.join(os.homedir(),'.dsh-mobile','read-bootstrap.cjs'));
              process.stdout.write(JSON.stringify(helper.readBootstrap($port)));
            })()
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_8))
        return FixedRemoteCommand(
            argv = listOf("node", "-e", "eval(Buffer.from('$encoded','base64').toString())"),
            dshPort = port,
        )
    }

    const val BOOTSTRAP_RELATIVE_PATH = ".dsh-mobile/read-bootstrap.cjs"
}

/** Immutable metadata for the only plugin package the Android client may install remotely. */
object DshSessionSyncInstallSpec {
    const val VERSION = "0.3.2"
    const val PROFILE = "web"
    const val FILE_NAME = "dsh-mobile-session-sync-$VERSION.tgz"
    const val SHA256 = "ce63c1cce67be22f94e99fe598e79cbae24a28d216242d3002c5d42083950fca"

    fun command(): FixedRemoteCommand = FixedRemoteCommand(
        listOf("node", "-e", encodedBootstrap()),
    )

    /**
     * Verifies the uploaded fixed package again on the Host, invokes only DSH's plugin add command,
     * and removes the temporary archive. No browser- or user-supplied shell fragment enters this
     * script.
     */
    private fun encodedBootstrap(): String {
        val script = """
            (()=>{
              const cp=require('child_process'),crypto=require('crypto'),fs=require('fs'),os=require('os'),path=require('path');
              const uploaded=path.resolve(process.cwd(),'$FILE_NAME'),expected='$SHA256';
              const storeDir=path.join(os.homedir(),'.dsh','plugin-artifacts','mobile');
              const file=path.join(storeDir,'$FILE_NAME');
              try{
                if(!fs.existsSync(uploaded))throw new Error('uploaded plugin package is missing');
                const actual=crypto.createHash('sha256').update(fs.readFileSync(uploaded)).digest('hex');
                if(actual!==expected)throw new Error('uploaded plugin checksum mismatch');
                fs.mkdirSync(storeDir,{recursive:true});
                fs.copyFileSync(uploaded,file);
                let executable='dsh',args=['plugin','--profile','$PROFILE','add',file];
                if(process.platform==='win32'){
                  const appData=process.env.APPDATA;
                  if(!appData)throw new Error('APPDATA is unavailable');
                  const cli=path.join(appData,'npm','node_modules','@deepseek-ai','dsh','lib','bin.js');
                  if(!fs.existsSync(cli))throw new Error('global dsh CLI was not found');
                  executable=process.execPath;args=[cli,...args];
                }
                const result=cp.spawnSync(executable,args,{cwd:os.homedir(),windowsHide:true,encoding:'utf8',timeout:120000});
                if(result.stdout)process.stdout.write(result.stdout);
                if(result.stderr)process.stderr.write(result.stderr);
                if(result.error)throw result.error;
                process.exitCode=result.status===null?124:result.status;
              }finally{try{fs.rmSync(uploaded,{force:true});}catch(_){}}
            })()
        """.trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_8))
        return "eval(Buffer.from('$encoded','base64').toString())"
    }
}

/**
 * Builds a fixed interactive terminal command. The command is deliberately closed over the
 * platform and restore enum; arbitrary executable/argument injection is not supported.
 */
object TerminalCommandBuilder {
    fun build(platform: RemotePlatform, strategy: TerminalRestoreStrategy): FixedRemoteCommand = when (platform) {
        RemotePlatform.WINDOWS -> {
            require(strategy is TerminalRestoreStrategy.PlainShell) {
                "Windows does not support tmux restore"
            }
            FixedRemoteCommand(listOf("cmd.exe"))
        }

        RemotePlatform.LINUX,
        RemotePlatform.DARWIN,
        -> when (strategy) {
            TerminalRestoreStrategy.PlainShell -> FixedRemoteCommand(
                listOf("sh", "-lc", "exec \"$DEFAULT_POSIX_SHELL\" -l"),
            )

            is TerminalRestoreStrategy.Tmux -> FixedRemoteCommand(
                listOf(
                    "tmux",
                    "new-session",
                    "-A",
                    "-s",
                    strategy.sessionName,
                    "--",
                    DEFAULT_POSIX_SHELL,
                    "-l",
                ),
            )
        }
    }

    private const val DEFAULT_POSIX_SHELL = "sh"
}

/** A host-scoped reference used by routing and tests, preserving duplicate IDs safely. */
data class HostScopedSessionRef(
    val hostId: HostId,
    val sessionId: String,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
    }

    fun toDshRef(): DshSessionRef = DshSessionRef(hostId, sessionId)

    companion object {
        fun from(ref: DshSessionRef): HostScopedSessionRef = HostScopedSessionRef(ref.hostId, ref.sessionId)
    }
}

/** A host-scoped workspace reference used by routing and tests. */
data class HostScopedWorkspaceRef(
    val hostId: HostId,
    val workspaceId: String,
) {
    init {
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
    }

    fun toDshRef(): DshWorkspaceRef = DshWorkspaceRef(hostId, workspaceId)

    companion object {
        fun from(ref: DshWorkspaceRef): HostScopedWorkspaceRef = HostScopedWorkspaceRef(ref.hostId, ref.workspaceId)
    }
}

/**
 * A small host-scoped registry. A sessionId is never used as a global key, preventing two Hosts
 * that happen to use the same local DSH id from overwriting each other.
 */
class HostScopedRegistry<T> {
    private val values = mutableMapOf<HostScopedSessionRef, T>()

    @Synchronized
    fun put(ref: HostScopedSessionRef, value: T) {
        values[ref] = value
    }

    @Synchronized
    fun get(ref: HostScopedSessionRef): T? = values[ref]

    @Synchronized
    fun remove(ref: HostScopedSessionRef): T? = values.remove(ref)

    @Synchronized
    fun removeHost(hostId: HostId): List<T> = values.entries
        .filter { it.key.hostId == hostId }
        .map { it.value }
        .also { values.entries.removeIf { entry -> entry.key.hostId == hostId } }

    @Synchronized
    fun snapshot(): Map<HostScopedSessionRef, T> = values.toMap()
}

/** Workspace counterpart of [HostScopedRegistry], also keyed by HostId. */
class HostScopedWorkspaceRegistry<T> {
    private val values = mutableMapOf<HostScopedWorkspaceRef, T>()

    @Synchronized
    fun put(ref: HostScopedWorkspaceRef, value: T) {
        values[ref] = value
    }

    @Synchronized
    fun get(ref: HostScopedWorkspaceRef): T? = values[ref]

    @Synchronized
    fun remove(ref: HostScopedWorkspaceRef): T? = values.remove(ref)

    @Synchronized
    fun removeHost(hostId: HostId): List<T> = values.entries
        .filter { it.key.hostId == hostId }
        .map { it.value }
        .also { values.entries.removeIf { entry -> entry.key.hostId == hostId } }

    @Synchronized
    fun snapshot(): Map<HostScopedWorkspaceRef, T> = values.toMap()
}
