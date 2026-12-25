package com.securedrop.lan

import android.app.Application
import com.securedrop.lan.discovery.LanDiscoveryEngine
import com.securedrop.lan.network.PersistentCookieJar
import com.securedrop.lan.network.SecureDropApi
import com.securedrop.lan.network.WsClient
import com.securedrop.lan.security.AppLockManager
import com.securedrop.lan.security.VaultStore
import com.securedrop.lan.server.EmbeddedLanHost
import com.securedrop.lan.transfer.TransferEngine
import com.securedrop.lan.util.DeviceCapabilities
import com.securedrop.lan.util.DeviceProfile
import com.securedrop.lan.util.MediaAndApkHelper
import com.securedrop.lan.util.TransferHistoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class SecureDropApplication : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    lateinit var capabilities: DeviceCapabilities
        private set
    lateinit var vault: VaultStore
        private set
    lateinit var historyStore: TransferHistoryStore
        private set
    lateinit var appLock: AppLockManager
        private set
    lateinit var cookieJar: PersistentCookieJar
        private set
    lateinit var api: SecureDropApi
        private set
    lateinit var wsClient: WsClient
        private set
    lateinit var discovery: LanDiscoveryEngine
        private set
    lateinit var embeddedHost: EmbeddedLanHost
        private set
    lateinit var transferEngine: TransferEngine
        private set
    lateinit var appState: SecureDropState
        private set

    override fun onCreate() {
        super.onCreate()
        capabilities = DeviceProfile.detect(this)
        vault = VaultStore(this)
        historyStore = TransferHistoryStore(this)
        appLock = AppLockManager(this, vault, historyStore)
        cookieJar = PersistentCookieJar(vault)
        val ua = if (capabilities.isTelevision) {
            "SecureDrop-AndroidTV/3.2 (${capabilities.deviceLabel})"
        } else {
            "SecureDrop-Android/3.2 (${capabilities.deviceLabel})"
        }
        api = SecureDropApi(vault, cookieJar, ua)
        wsClient = WsClient(this, api, appScope)
        discovery = LanDiscoveryEngine(this, appScope, capabilities.recommendedScanConcurrency)
        embeddedHost = EmbeddedLanHost(this, appScope, capabilities, discovery)
        transferEngine = TransferEngine(this, api, wsClient, vault, capabilities, historyStore)

        // Sweep auto-expiring received files if user enabled Auto-Burn storage protection
        val burnHours = vault.getPlain("auto_burn_hours", "0")?.toIntOrNull() ?: 0
        if (burnHours > 0) {
            MediaAndApkHelper.sweepExpiredDownloads(this, burnHours)
        }

        appState = SecureDropState(
            context = this,
            scope = appScope,
            caps = capabilities,
            vault = vault,
            historyStore = historyStore,
            appLock = appLock,
            api = api,
            ws = wsClient,
            discovery = discovery,
            embeddedHost = embeddedHost,
            transferEngine = transferEngine,
        )
    }
}
