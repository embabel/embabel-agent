package com.embabel.agent.codemode.prototype.services.scenarios

import com.embabel.agent.codemode.prototype.lisp.TypedLisp
import com.embabel.agent.codemode.prototype.services.api.ServiceEnvironment
import com.embabel.agent.codemode.prototype.services.api.SourceCheck
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource

class LispReferenceTest {
    @ParameterizedTest
    @EnumSource(ChangeJob::class)
    fun suppliedProgramMatchesAllPortfolios(job: ChangeJob) {
        val source = program(job)
        fun replay(fixture: ChangeFixture): FollowUpReport {
            val env = ServiceEnvironment(fixture.catalog, Unit::class.java, FollowUpReport::class.java)
            assertEquals(SourceCheck.TypeChecked, env.withLanguage(TypedLisp).languageServices.check(source))
            return languageReplay("LISP", fixture, source).also { fixture.verifyCalls() }
        }
        for (portfolio in Portfolio.entries) {
            ChangeFixture(portfolio, provider = null).use { fixture ->
                assertEquals(fixture.expected(job), replay(fixture), "$portfolio $job")
            }
        }
        for (case in HoldoutTest().cases()) {
            ChangeFixture(Portfolio.BASE, case.snapshot(), provider = null).use { fixture ->
                assertEquals(case.expected.getValue(job.name), replay(fixture), "${case.name} $job")
            }
        }
    }

    private fun program(job: ChangeJob): String {
        val selection = when (job) {
            ChangeJob.RECOVERY -> """
                (sort-by-desc (fn [x] (:score x)) (sort-by (fn [x] (:customer x)) best))
            """
            ChangeJob.REGIONAL -> """
                (mapcat (fn [g]
                  (let [xs (sort-by (fn [x] (:customer x)) (val g))
                        mid (median (map (fn [x] (:score x)) xs))]
                    (take 1 (sort-by (fn [x] (abs (- (to-float (:score x)) mid))) xs))))
                  (sort-by (fn [g] (key g)) (group-by (fn [x] (:region x)) best)))
            """
            // Enumerate pairs in tuple order so stable sorts retain the final tie-break.
            ChangeJob.CAPACITY -> """
                (let [ordered (sort-by (fn [x] (:customer x)) by-sku)
                      pairs (mapcat (fn [a]
                        (map (fn [b] {:rows [a b] :loss (+ (:score a) (:score b))
                                       :margin (+ (:margin a) (:margin b))})
                          (filter (fn [b] (and (< (:customer a) (:customer b))
                                               (not= (:region a) (:region b))
                                               (not= (:sku a) (:sku b)))) ordered))) ordered)
                      ranked (sort-by-desc (fn [p] (:loss p)) (sort-by-desc (fn [p] (:margin p)) pairs))]
                  (mapcat (fn [p] (:rows p)) (take 1 ranked)))
            """
        }
        return """
            (let<- [history (accounts/history accounts) blocked (care/blocked care) options (stock/options stock)]
              (let [eligible (mapcat (fn [h]
                      (let [id (:customer h) avg (quot (sum (:prior h)) (count (:prior h)))
                            loss (- avg (:current h))]
                        (if (and (not (contains? blocked id)) (> (* loss 10) (* avg 3)))
                          (map (fn [o] {:customer id :region (:region h) :score loss
                                        :sku (:sku o) :margin (:margin o)})
                            (filter (fn [o] (and (= id (:customer o)) (> (:units o) 0)
                                                 (>= (:margin o) 20) (<= (:days o) (:deadline h)))) options))
                          []))) history)
                    by-sku (sort-by (fn [x] (:sku x)) eligible)
                    best (distinct-by (fn [x] (:customer x)) (sort-by-desc (fn [x] (:margin x)) by-sku))
                    selected ${selection.trimIndent()}]
                {:rows (map (fn [x] {:customer (:customer x) :score (:score x) :route (:sku x)}) selected)}))
        """.trimIndent()
    }
}
