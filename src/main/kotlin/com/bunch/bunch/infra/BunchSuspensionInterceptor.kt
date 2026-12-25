package com.bunch.bunch.infra

import com.bunch.bunch.application.BunchSuspensionGuard
import com.bunch.bunch.domain.BunchMembershipRepository
import com.bunch.bundle.domain.BundleRepository
import com.bunch.bundle.domain.BundleStatus
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.HandlerMapping

/**
 * Keeps everyone, its members too, from using a suspended bunch (admin specification 9.3.12 logic 3). The rules are
 * here so that the features themselves need not know of suspensions; a bunch that is not suspended is passed through.
 */
@Component
class BunchSuspensionInterceptor(
    private val guard: BunchSuspensionGuard,
    private val memberships: BunchMembershipRepository,
    private val bundles: BundleRepository
) : HandlerInterceptor {
    override fun preHandle(
        request: HttpServletRequest,
        response: HttpServletResponse,
        handler: Any
    ): Boolean {
        // Who is not signed in is answered as before.
        val memberId = SecurityContextHolder.getContext().authentication?.principal?.toString()?.toLongOrNull()
            ?: return true
        val pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE)?.toString()
            ?: return true
        val route = "${request.method} ${pattern.replace(VARIABLE, "{}")}"
        val ids = ids(request, pattern)

        if (route.substringAfter(' ').startsWith(BUNCH)) {
            val bunchId = ids.firstOrNull() ?: return true
            checkBunch(request, route, memberId, bunchId, ids.getOrNull(1))
            if (route == FOLLOW) ids.getOrNull(1)?.let(guard::requireProfileAvailable)
        } else if (route in ACTS_AS_CURRENT_BUNCH) {
            memberships.findFirstByMemberIdAndStatusOrderByLastUsedAtDescIdDesc(memberId)
                ?.let { guard.requireNotSuspended(it.bunch.id) }
        }
        return true
    }

    private fun checkBunch(
        request: HttpServletRequest,
        route: String,
        memberId: Long,
        bunchId: Long,
        secondId: Long?
    ) {
        if (guard.active(bunchId) == null) return
        if (memberships.findByMemberIdAndBunchIdAndStatus(memberId, bunchId) == null) {
            // Others may not read what the bunch shows of itself; the rest is refused by the features as before.
            if (route in SHOWN_TO_OTHERS) guard.requireProfileAvailable(bunchId)
            return
        }
        if (route in OPEN_TO_MEMBERS || readsPublished(request, route, bunchId, secondId)) return
        guard.requireNotSuspended(bunchId)
    }

    // The bundles a bunch published before stay readable to its members; its drafts do not.
    private fun readsPublished(
        request: HttpServletRequest,
        route: String,
        bunchId: Long,
        bundleId: Long?
    ): Boolean = when (route) {
        BUNDLE_LIST -> request.getParameter("status") == BundleStatus.PUBLISHED.name
        in BUNDLE_READS -> bundleId != null && bundles.findById(bundleId)
            .map { it.bunchId == bunchId && it.status == BundleStatus.PUBLISHED }
            .orElse(false)
        else -> false
    }

    // The numbers of the path in the order the pattern names them.
    private fun ids(
        request: HttpServletRequest,
        pattern: String
    ): List<Long?> {
        val values = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE) as? Map<*, *>
            ?: return emptyList()
        return VARIABLE.findAll(pattern)
            .map { values[it.value.removeSurrounding("{", "}")]?.toString()?.toLongOrNull() }
            .toList()
    }

    companion object {
        private val VARIABLE = Regex("\\{[^/}]+}")
        private const val BUNCH = "/api/v1/bunches/{}"
        private const val FOLLOW = "PUT $BUNCH/following/{}"
        private const val BUNDLE_LIST = "GET $BUNCH/bundles"
        private val BUNDLE_READS = setOf("GET $BUNCH/bundles/{}", "GET $BUNCH/bundles/{}/locations")

        // Coming in to be told of the suspension, leaving, handing over, deleting, and reporting (9.3.20 logic 4).
        private val OPEN_TO_MEMBERS = setOf(
            "GET $BUNCH/home",
            "GET $BUNCH/members",
            "GET $BUNCH/memberships",
            "GET $BUNCH/published-bundles",
            "GET $BUNCH/published-bundles/{}",
            // A tap on the suspension push switches to the bunch before showing it (5.12.2).
            "PUT $BUNCH/last-used",
            "POST $BUNCH/leave",
            "POST $BUNCH/owner-transfer",
            "POST $BUNCH/deletion",
            "POST $BUNCH/reports"
        )
        private val SHOWN_TO_OTHERS = setOf(
            "GET $BUNCH/home",
            "GET $BUNCH/members",
            "GET $BUNCH/published-bundles",
            "GET $BUNCH/published-bundles/{}",
            "GET $BUNCH/followers",
            "GET $BUNCH/following"
        )

        // What is done in the name of the current bunch without naming it. Reports are not among them.
        private val ACTS_AS_CURRENT_BUNCH = setOf(
            "POST /api/v1/bundles/{}/comments",
            "DELETE /api/v1/bundles/{}/comments/{}",
            "PUT /api/v1/bundles/{}/like",
            "DELETE /api/v1/bundles/{}/like",
            "PUT /api/v1/bundles/{}/locations/{}/pin",
            "DELETE /api/v1/pinned-places/{}",
            "PUT /api/v1/feed/advertisements/{}/pin",
            "PUT /api/v1/feed/advertisements/{}/like",
            "DELETE /api/v1/feed/advertisements/{}/like",
            "PUT /api/v1/feed/advertisements/{}/hide"
        )
    }
}
