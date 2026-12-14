package com.bunch.push.domain

import org.springframework.data.jpa.repository.JpaRepository

interface PushPreferenceRepository : JpaRepository<PushPreference, Long>
