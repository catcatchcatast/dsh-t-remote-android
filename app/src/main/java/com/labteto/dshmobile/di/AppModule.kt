package com.labteto.dshmobile.di

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.labteto.dshmobile.connection.ConnectionManager
import com.labteto.dshmobile.connection.HostsStore
import com.labteto.dshmobile.core.wire.WireJson
import com.labteto.dshmobile.data.SessionStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

private val Context.appDataStore: DataStore<Preferences> by preferencesDataStore(name = "dsh_mobile")

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun provideDataStore(@ApplicationContext context: Context): DataStore<Preferences> = context.appDataStore

    @Provides
    @Singleton
    fun provideOkHttpClient(
        tailnetManager: com.labteto.dshmobile.tailnet.TailnetManager,
    ): OkHttpClient = OkHttpClient.Builder()
        .proxySelector(object : java.net.ProxySelector() {
            private val fallback = java.net.ProxySelector.getDefault()
            override fun select(uri: java.net.URI?): List<java.net.Proxy> {
                val host = uri?.host?.trim()?.lowercase()?.removeSuffix(".") ?: ""
                if (host.endsWith(".ts.net") ||
                    com.labteto.dshmobile.tailnet.TailnetRoutingSocketFactory.isTailnetHostLiteral(host) ||
                    tailnetManager.resolveTailnetAddresses(host) != null
                ) {
                    return listOf(java.net.Proxy.NO_PROXY)
                }
                return fallback?.select(uri) ?: listOf(java.net.Proxy.NO_PROXY)
            }
            override fun connectFailed(uri: java.net.URI?, sa: java.net.SocketAddress?, ioe: java.io.IOException?) {
                fallback?.connectFailed(uri, sa, ioe)
            }
        })
        .dns(object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                tailnetManager.resolveTailnetAddressesBlocking(hostname)?.let { return it }
                if (hostname.trim().lowercase().removeSuffix(".").endsWith(".ts.net")) {
                    throw java.net.UnknownHostException("Embedded Tailscale did not resolve $hostname")
                }
                return okhttp3.Dns.SYSTEM.lookup(hostname)
            }
        })
        .socketFactory(com.labteto.dshmobile.tailnet.TailnetRoutingSocketFactory(tailnetManager))
        .eventListener(object : okhttp3.EventListener() {
            override fun dnsEnd(call: okhttp3.Call, domainName: String, inetAddressList: List<java.net.InetAddress>) {
                android.util.Log.i("DshNetDiag", "dnsEnd host=$domainName addrs=$inetAddressList")
            }
            override fun connectFailed(
                call: okhttp3.Call,
                inetSocketAddress: java.net.InetSocketAddress,
                proxy: java.net.Proxy,
                protocol: okhttp3.Protocol?,
                ioe: java.io.IOException,
            ) {
                android.util.Log.w("DshNetDiag", "connectFailed addr=$inetSocketAddress err=${ioe.javaClass.name}: ${ioe.message} cause=${ioe.cause?.javaClass?.name}: ${ioe.cause?.message}")
            }
            override fun secureConnectEnd(call: okhttp3.Call, handshake: okhttp3.Handshake?) {
                android.util.Log.i("DshNetDiag", "secureConnectEnd tls=${handshake?.tlsVersion} cipher=${handshake?.cipherSuite}")
            }
            override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) {
                android.util.Log.w("DshNetDiag", "callFailed host=${call.request().url.host}:${call.request().url.port} err=${ioe.javaClass.name}: ${ioe.message} cause=${ioe.cause?.javaClass?.name}: ${ioe.cause?.message}")
            }
        })
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .pingInterval(45, TimeUnit.SECONDS)
        .build()

    @Provides
    @Singleton
    fun provideWireJson(): Json = WireJson

    @Provides
    fun provideIoDispatcher(): kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO

    /**
     * The process-wide session store. Built here rather than by an `@Inject` constructor because the store itself is
     * platform-neutral (it moves to `:sharedUi` for iOS): Android hands it its resources, preferences and log through
     * [AndroidStorePlatform], the connection as `HarnessConnection`, and `HostsStore` as its `LastSessionStore`.
     */
    @Provides
    @Singleton
    fun provideSessionStore(
        @ApplicationContext context: Context,
        connection: ConnectionManager,
        hostsStore: HostsStore,
        peerMeshManager: com.labteto.dshmobile.tailnet.PeerMeshManager,
    ): SessionStore = SessionStore(AndroidStorePlatform(context), connection, hostsStore).also { store ->
        peerMeshManager.bindActiveHostProvider { store.activeHostId.value }
        store.bindNudgeOfflinePeers { peerMeshManager.nudgeOfflinePeers() }
        store.bindActiveWorkListener { active -> connection.setHasActiveWork(active) }
        connection.bindOnWakeCallback { store.onWakeOrNetworkRecovered() }
        val bridgeScope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default,
        )
        bridgeScope.launch {
            peerMeshManager.peerConnectedEvents.collect { hostId -> store.onPeerBecameOnline(hostId) }
        }
        bridgeScope.launch {
            peerMeshManager.peerOfflineEvents.collect { hostId -> store.onPeerOffline(hostId) }
        }
        bridgeScope.launch {
            peerMeshManager.peerHomes.collect { homes -> store.updatePeerHomes(homes) }
        }
    }
}
