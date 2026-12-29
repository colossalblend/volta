package com.ars3nb.volta.core.balancer

import com.ars3nb.volta.core.server.ServerClassifier
import com.ars3nb.volta.data.model.BalancerScope
import com.ars3nb.volta.data.model.ConnectMode
import com.ars3nb.volta.data.model.ServerEntity

/**
 * «Авто по подписке»: the auto modes (Home+LTE, Home, LTE) limited to one subscription's
 * individual servers. The connect-time pick, background comparison and guard share this policy.
 */
object SubscriptionScope {

    /**
     * The subscription the auto pick is limited to right now, or null for all of them.
     * Null as well when the choice no longer applies: the feature is off, the mode is
     * manual or the simple screen's (which can't show the choice), the subscription is
     * gone (a tile or the widget then simply connects in the plain mode), or there is
     * only one subscription left, where the choice isn't offered.
     */
    fun effective(
        chosen: Long,
        enabled: Boolean,
        mode: ConnectMode,
        simpleMode: Boolean,
        subscriptionIds: Collection<Long>
    ): Long? = chosen.takeIf {
        enabled && !simpleMode && mode.scope != null && it > 0 &&
            it in subscriptionIds && subscriptionIds.toSet().size >= 2
    }

    /**
     * Only [effective] can lift a subscription limit. An empty group or a refresh must
     * not expose nodes outside that subscription, even temporarily.
     * A null scope asks about available groups; it never enables a provider balancer.
     */
    fun pool(servers: List<ServerEntity>, subscriptionId: Long?, scope: BalancerScope?): List<ServerEntity> {
        val eligible = servers.filter {
            (subscriptionId == null || it.subscriptionId == subscriptionId) && ServerClassifier.isAutoCandidate(it)
        }
        if (scope != null && AutoBalancer.poolFor(eligible, scope).isEmpty()) return emptyList()
        return eligible
    }
}
