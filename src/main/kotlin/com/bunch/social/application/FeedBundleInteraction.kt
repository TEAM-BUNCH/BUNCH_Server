package com.bunch.social.application

import com.bunch.bunch.domain.BunchMembership
import com.bunch.bundle.domain.Bundle

data class FeedBundleInteraction(
    val bundle: Bundle,
    val actor: BunchMembership
)
