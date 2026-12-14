package com.bunch.bunch.api.dto

import com.bunch.bunch.domain.CharacterType
import com.bunch.bunch.domain.Visibility

data class CreateBunchRequest(
    val name: String,
    val introduction: String,
    val visibility: Visibility,
    val characterType: CharacterType
)

data class InvitationRequest(val invitation: String)

data class ValidateBunchIntroductionRequest(val introduction: String)
