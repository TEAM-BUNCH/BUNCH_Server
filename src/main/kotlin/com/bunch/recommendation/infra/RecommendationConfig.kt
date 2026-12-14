package com.bunch.recommendation.infra

import com.bunch.global.image.ImageQuality
import com.bunch.recommendation.domain.BuiltInSpecialDays
import com.bunch.recommendation.domain.BuiltInTitleSentences
import com.bunch.recommendation.domain.CandidateExpiry
import com.bunch.recommendation.domain.CandidateMatcher
import com.bunch.recommendation.domain.CardSelector
import com.bunch.recommendation.domain.PhotoClusterer
import com.bunch.recommendation.domain.RecommendationSettings
import com.bunch.recommendation.domain.SpecialDayCalendar
import com.bunch.recommendation.domain.TitleContextBuilder
import com.bunch.recommendation.domain.TitleGenerator
import com.bunch.recommendation.domain.TitleSentenceSource
import com.bunch.recommendation.domain.combination.BundleCombiner
import com.bunch.recommendation.domain.combination.BundleExpiry
import com.bunch.recommendation.domain.combination.BundleVisibility
import com.bunch.recommendation.domain.combination.CombinationSettings
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/**
 * Creates the calculation classes of the recommended bundles. They have no Spring annotation, so they stay plain
 * classes that a test can make by hand.
 *
 * [DB 연동 지점] 제목 문장을 DB에서 관리하게 되면 [titleSentenceSource]를, 공휴일을 공공 달력에서 받게 되면
 * [specialDayCalendar]를 DB 구현으로 바꾼다. 제목 생성기는 고치지 않는다.
 */
@Configuration
class RecommendationConfig {
    @Bean
    fun recommendationSettings(): RecommendationSettings = RecommendationSettings()

    @Bean
    fun photoClusterer(settings: RecommendationSettings): PhotoClusterer = PhotoClusterer(settings)

    @Bean
    fun cardSelector(settings: RecommendationSettings): CardSelector = CardSelector(settings)

    @Bean
    fun candidateMatcher(): CandidateMatcher = CandidateMatcher()

    @Bean
    fun candidateExpiry(settings: RecommendationSettings): CandidateExpiry = CandidateExpiry(settings)

    @Bean
    fun titleContextBuilder(): TitleContextBuilder = TitleContextBuilder()

    @Bean
    fun titleSentenceSource(): TitleSentenceSource = BuiltInTitleSentences()

    @Bean
    fun specialDayCalendar(): SpecialDayCalendar = BuiltInSpecialDays()

    @Bean
    fun titleGenerator(
        sentences: TitleSentenceSource,
        calendar: SpecialDayCalendar,
        settings: RecommendationSettings
    ): TitleGenerator = TitleGenerator(sentences, calendar, settings)

    // The numbers of the new combination (specification 12). The photo box calculates the quality of a photo with the
    // ones of the quality table, so they are made once here, where all the numbers are.
    @Bean
    fun combinationSettings(): CombinationSettings = CombinationSettings()

    @Bean
    fun imageQuality(settings: CombinationSettings): ImageQuality = ImageQuality(settings.quality)

    @Bean
    fun bundleVisibility(settings: CombinationSettings): BundleVisibility = BundleVisibility(settings)

    @Bean
    fun bundleExpiry(settings: CombinationSettings): BundleExpiry = BundleExpiry(settings)

    // The combination of the photos of a bunch into recommended bundles (specification 2). The clock is not used here:
    // it is only read when a day is named, and a test may have replaced it with one that answers nothing yet.
    @Bean
    fun bundleCombiner(
        settings: CombinationSettings,
        clock: Clock
    ): BundleCombiner = BundleCombiner(settings, clock = clock)
}
