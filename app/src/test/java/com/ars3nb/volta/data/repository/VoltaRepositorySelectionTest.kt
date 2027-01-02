package com.ars3nb.volta.data.repository

import android.app.Application
import androidx.datastore.preferences.core.edit
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.data.db.VoltaDatabase
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.SubscriptionEntity
import com.ars3nb.volta.data.prefs.dataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class VoltaRepositorySelectionTest {
    @Test fun proxyAutoNeverFallsBackToRegularServers(): Unit = runBlocking {
        assertEquals(2, repo.importProxies("http://one.example:8080\nsocks5://two.example:1080"))
        assertEquals(ConnectMode.AUTO_PROXY, repo.connectMode.first())
        dao.insert(home)
        val first = requireNotNull(dao.getSelected())
        repo.deleteServer(first.id)
        val second = requireNotNull(dao.getSelected())
        assertEquals(true, second.isProxy && second.id != first.id)
        repo.deleteServer(second.id)
        assertNull(dao.getSelected())
    }
    @Test fun gamingAndAiCanBeCombinedWithoutEscapingAiOnFailure(): Unit = runBlocking {
        val first = dao.insert(home.copy(remark = "Germany (AI)", isSelected = true))
        dao.insert(home.copy(remark = "Germany", address = "192.0.2.4", ewmaMs = 1))
        repo.setAutoOptions(ConnectMode.AUTO_HOME_LTE, 0L, true, true)
        assertEquals(true, repo.gaming.first())
        assertEquals(true, repo.aiOnly.first())
        repo.deleteServer(first)
        assertNull(dao.getSelected())
        repo.setAutoOptions(ConnectMode.AUTO_HOME_LTE, 0L, false, false)
        assertEquals(false, repo.aiOnly.first())
    }
    @Test fun replacementStaysInCountryUntilAutoIsRestored(): Unit = runBlocking {
        val first = dao.insert(home.copy(remark = "🇦🇱 Albania", isSelected = true))
        val second = dao.insert(home.copy(remark = "🇦🇱 Албания", address = "192.0.2.3"))
        dao.insert(home.copy(remark = "🇩🇪 Germany", address = "192.0.2.4", ewmaMs = 1))
        repo.setAutoCountry("AL", ConnectMode.AUTO_HOME_LTE)
        repo.deleteServer(first)
        assertEquals(second, dao.getSelected()?.id)
        repo.deleteServer(second)
        assertNull(dao.getSelected())
        assertEquals("AL", repo.autoCountry.first())
        repo.setAutoCountry("", ConnectMode.AUTO_HOME_LTE)
        assertEquals("", repo.autoCountry.first())
        repo.setAutoCountry("DE", ConnectMode.AUTO_HOME)
        repo.setConnectMode(ConnectMode.MANUAL)
        assertEquals("", repo.autoCountry.first())
    }

    @Test fun reserveExpiresAndCannotCrossRoutesOrSubscriptionEdits() {
        val route = RepositoryRoute(1, "wifi")
        val node = ServerEntity(id = 3, subscriptionId = 7, remark = "Berlin", address = "test.invalid", port = 443)
        val spare = FastReserve(1, node, route, 100)
        assertEquals(true, spare.matches(1, node, route, 180099))
        assertEquals(false, spare.matches(1, node, route, 180100))
        assertEquals(false, spare.matches(1, node, route.copy(generation = 2), 101))
        assertEquals(false, spare.matches(1, node.copy(subscriptionId = 8), route, 101))
        assertEquals(false, spare.matches(1, node.copy(port = 8443), route, 101))
        assertEquals(false, spare.matches(2, node, route, 101))
    }
    private val context: Application = RuntimeEnvironment.getApplication()
    private val db = VoltaDatabase.get(context)
    private val dao = db.serverDao()
    private val repo by lazy { VoltaRepository(context) }
    private val home = ServerEntity(
        remark = "home", address = "192.0.2.1", port = 443, uuid = "00000000-0000-4000-8000-000000000002"
    )
    private val balancer = "vless://00000000-0000-4000-8000-000000000001@192.0.2.2:443#Auto"

    // The Room singleton and the selected mode can outlive a Robolectric test method.
    @Before
    @After
    fun resetStorage(): Unit = runBlocking(Dispatchers.IO) {
        db.clearAllTables()
        context.dataStore.edit { it.clear() }
    }

    @Test
    fun deletingTheLastIndividualNodeDoesNotSelectAProviderBalancer(): Unit = runBlocking {
        val id = dao.insert(home.copy(isSelected = true))
        dao.insert(home.copy(remark = "Auto", role = ServerRole.AUTO, ewmaMs = 1))
        repo.deleteServer(id)
        assertNull(dao.getSelected())
    }

    @Test
    fun deletingTheSelectedNodeCannotPromoteABalancerWithAnOverriddenRole(): Unit = runBlocking {
        val id = dao.insert(home.copy(isSelected = true))
        dao.insert(home.copy(remark = "Auto", role = ServerRole.NORMAL, roleManual = true, ewmaMs = 1))
        val individual = dao.insert(home.copy(remark = "Other", ewmaMs = 200))
        repo.deleteServer(id)
        assertEquals(individual, dao.getSelected()?.id)
    }

    @Test
    fun importedBalancerRemainsAvailableForExplicitManualSelection(): Unit = runBlocking {
        val node = requireNotNull(repo.importShareLink(balancer))
        assertEquals(ServerRole.AUTO, node.role)
        assertNull(dao.getSelected())
        repo.setConnectMode(ConnectMode.MANUAL)
        repo.selectServer(node.id)
        assertEquals(node.id, dao.getSelected()?.id)
        assertEquals(node.rawLink, dao.getSelected()?.rawLink)
    }

    @Test
    fun replacingSelectedSubscriptionWithOnlyAutoDoesNotUseTheFirstRow(): Unit = runBlocking {
        val sub = db.subscriptionDao().insert(SubscriptionEntity(name = "one", url = "data:$balancer"))
        dao.insert(home.copy(subscriptionId = sub, isSelected = true))
        repo.refreshSubscription(sub)
        assertEquals(ServerRole.AUTO, dao.getBySubscription(sub).single().role)
        assertNull(dao.getSelected())
    }

    @Test
    fun refreshPreservesAnExplicitManualChoiceWithTheSameIdentity(): Unit = runBlocking {
        val sub = repo.addSubscription("one", "data:$balancer")
        val id = dao.getBySubscription(sub).single().id
        repo.setConnectMode(ConnectMode.MANUAL)
        repo.selectServer(id)
        repo.refreshSubscription(sub)
        assertEquals(id, dao.getSelected()?.id)
        assertEquals(ServerRole.AUTO, dao.getSelected()?.role)
    }

    @Test
    fun deletedNodeCannotEscapeAnAutoOnlySubscription(): Unit = runBlocking {
        val sub = db.subscriptionDao().insert(SubscriptionEntity(name = "one", url = "data:one"))
        val other = db.subscriptionDao().insert(SubscriptionEntity(name = "two", url = "data:two"))
        val id = dao.insert(home.copy(subscriptionId = sub, isSelected = true))
        dao.insert(home.copy(subscriptionId = sub, role = ServerRole.AUTO))
        dao.insert(home.copy(subscriptionId = other, ewmaMs = 1))
        repo.setConnectMode(ConnectMode.AUTO_HOME_LTE)
        repo.setAutoBySubscription(true)
        repo.setAutoSubscription(sub)
        repo.deleteServer(id)
        assertNull(dao.getSelected())
    }
}
