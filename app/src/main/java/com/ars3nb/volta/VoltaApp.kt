package com.ars3nb.volta

import android.app.Application
import android.content.Context
import android.content.res.Resources
import com.ars3nb.volta.core.locale.AppLanguage
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.ars3nb.volta.core.HwidProvider
import com.ars3nb.volta.core.gemini.GeminiChecks
import com.ars3nb.volta.data.db.VoltaDatabase
import com.ars3nb.volta.core.helper.ProxyHelper
import com.ars3nb.volta.core.openflux.OpenFluxRunner
import com.ars3nb.volta.core.update.AppUpdater
import com.ars3nb.volta.core.vpn.NetworkWatcher
import com.ars3nb.volta.core.vpn.VoltaVpnService
import com.ars3nb.volta.data.repository.VoltaRepository
import com.ars3nb.volta.ui.widget.VoltaWidget
import com.ars3nb.volta.worker.ConnectionGuard
import com.ars3nb.volta.worker.SubscriptionRefreshWorker
// updateAll is a top-level extension in androidx.glance.appwidget, not a member.
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

class VoltaApp : Application() {

    /** The base context as Android gave it, before [AppLanguage.wrap]. */
    private var plainBase: Context? = null

    /** In the language picked in Settings (Android 12 and older; 13+ does it itself). */
    override fun attachBaseContext(base: Context) {
        plainBase = base
        super.attachBaseContext(AppLanguage.wrap(base))
    }

    /**
     * Android 12 and older: after a language switch the app's own texts (notification,
     * verdicts, toasts) follow it at once, not after a restart. 13+ does this itself.
     */
    override fun getResources(): Resources {
        val current = super.getResources()
        val plain = plainBase ?: return current
        return AppLanguage.applicationResources(plain, current)
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    lateinit var repository: VoltaRepository
        private set

    /** New builds from GitHub: the settings screen, the home banner and the worker. */
    val updater: AppUpdater by lazy { AppUpdater(this, appScope) }

    /** Whether Gemini works through each server: the checks and their last verdicts. */
    val gemini: GeminiChecks by lazy {
        GeminiChecks(this, appScope) { id -> VoltaDatabase.get(this).serverDao().getById(id) }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        OpenFluxRunner.init(this)
        ProxyHelper.init(this)
        // Constructing the repository also arms the VPN service failover provider.
        repository = VoltaRepository(this)

        appScope.launch {
            repository.ensureSeeded()
            // MediaDrm is slow on some devices; warm the cache off the main thread so no
            // screen ever blocks on the first read.
            if (System.getProperty("volta.shots").isNullOrBlank()) {
                runCatching { HwidProvider.getHwid(this@VoltaApp) }
            }
        }

        // The home-screen widget has no lifecycle of its own — push state to it.
        // StateFlow already conflates equal values, so no distinctUntilChanged here.
        appScope.launch {
            VoltaVpnService.state.collectLatest {
                runCatching { VoltaWidget().updateAll(this@VoltaApp) }
            }
        }

        // Retire stale measurements immediately; only a settled usable path starts a refresh.
        NetworkWatcher(this, appScope) { repository.onNetworkChanged() }.start { repository.forgetNetwork() }

        // Every two minutes while the VPN is on and the screen is on: the sites (Home+LTE
        // only) and the server in use, pinged directly; a dead one or the wrong group
        // is replaced.
        ConnectionGuard(appScope, repository).start(this)

        // Off by default; when switched on, checks Gemini on each server it connects to.
        repository.observeGemini(appScope, gemini)
        gemini.start()

        // Quiet background refresh. The worker itself honours each subscription's own
        // update interval, so waking hourly costs almost nothing; UPDATE (not KEEP) lets
        // a new build change the schedule instead of freezing the first one forever.
        val work = PeriodicWorkRequestBuilder<SubscriptionRefreshWorker>(1, TimeUnit.HOURS)
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .setRequiresBatteryNotLow(true)
                    .build()
            )
            .build()
        // WorkManager's own startup provider has always run by now in the app; the screen
        // tests start VoltaApp under Robolectric, where it may not have.
        if (!WorkManager.isInitialized()) return
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "volta_sub_refresh",
            ExistingPeriodicWorkPolicy.UPDATE,
            work
        )
    }

    companion object {
        lateinit var instance: VoltaApp
            private set
    }
}
