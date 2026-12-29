package com.ars3nb.volta.data.db

import android.app.Application
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ars3nb.volta.data.model.ServerEntity
import com.ars3nb.volta.data.model.ServerRole
import com.ars3nb.volta.data.model.SubscriptionEntity
import com.ars3nb.volta.data.model.TrafficDayEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * The database opens on a phone that had the previous version. Room refuses to open a
 * migrated table that differs in any way from what it would create itself, so a slip
 * in the migration's SQL would crash every updated app on start.
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [35], application = Application::class)
class VoltaDatabaseTest {

    private val context: Application = RuntimeEnvironment.getApplication()

    @Test
    fun replacementNeverPicksAProviderBalancerButKeepsAnExplicitSelection(): Unit = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, VoltaDatabase::class.java).build()
        try {
            val sub = db.subscriptionDao().insert(SubscriptionEntity(name = "Fixture", url = "https://example.invalid"))
            val dao = db.serverDao()
            val removed = ServerEntity(id = 1, subscriptionId = sub, remark = "Old", address = "old.invalid",
                port = 443, isSelected = true)
            val auto = removed.copy(id = 2, remark = "Auto", role = ServerRole.AUTO, isSelected = false)
            val home = removed.copy(id = 3, remark = "Home", sortOrder = 1, isSelected = false)
            dao.insert(removed)
            dao.replaceSubscription(sub, listOf(auto, home))
            assertEquals(home.id, dao.getSelected()?.id)
            dao.replaceSubscription(sub, listOf(auto))
            assertNull(dao.getSelected())
            dao.selectServer(auto.id)
            dao.replaceSubscription(sub, listOf(auto.copy(isSelected = true), home))
            assertEquals(auto.id, dao.getSelected()?.id)
        } finally {
            db.close()
        }
    }

    @Test
    fun migrationsRunInOneUnbrokenChain() {
        val steps = VoltaDatabase.MIGRATIONS.map { it.startVersion to it.endVersion }
        assertEquals((1 until steps.size + 1).map { it to it + 1 }, steps)
    }

    @Test
    fun version7DatabaseOpensWithTrafficTable(): Unit = runBlocking {
        val name = "migration-7-8.db"
        context.deleteDatabase(name)
        // A database as version 7 left it: everything but the traffic table.
        Room.databaseBuilder(context, VoltaDatabase::class.java, name).build().apply {
            openHelper.writableDatabase.apply {
                execSQL("DROP TABLE traffic_days")
                version = 7
            }
            close()
        }

        val db = Room.databaseBuilder(context, VoltaDatabase::class.java, name)
            .addMigrations(*VoltaDatabase.MIGRATIONS)
            .build()
        try {
            val dao = db.trafficDao()
            dao.add(20_000, 10, 20)
            dao.add(20_000, 1, 2)
            dao.add(20_001, 0, 5)
            assertEquals(
                listOf(TrafficDayEntity(20_000, 11, 22), TrafficDayEntity(20_001, 0, 5)),
                dao.observeSince(0).first()
            )
            dao.deleteBefore(20_001)
            assertEquals(listOf(TrafficDayEntity(20_001, 0, 5)), dao.observeSince(0).first())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
